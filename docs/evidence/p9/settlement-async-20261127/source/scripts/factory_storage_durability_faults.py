"""Verify factory commit order and shared fencing using Linux syscall injection.

Runs only owned JVMs against fresh directories and the packaged plugin. Each fault
position comes from a successful reference trace, then is checked against the
actual injected syscall. This is not a machine power-loss or Minecraft UI test.
"""
import argparse
from collections import Counter
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import signal
import subprocess
import sys
import time


ROOT = Path(__file__).resolve().parents[1]
FIXTURE = ROOT / "scripts/fixtures/FactoryStorageDurabilityProbe.java"
LEDGER = "factory-v1.checkpoint"
ROSTER = "factory-organization-v1.checkpoint"
RECEIPTS = "factory-relay/inbox-v1.checkpoint"
JOURNAL = "factory-relay/transaction-v1.checkpoint"
RECORDS = {LEDGER, ROSTER, RECEIPTS, JOURNAL}


def snapshot(directory):
    return {str(path.relative_to(directory)): path.read_bytes()
            for path in directory.rglob("*") if path.is_file()}


def events(trace):
    result, counts = [], Counter()
    for line in trace.read_text().splitlines():
        assert "<unfinished ...>" not in line and "resumed>" not in line, "Interleaved syscalls"
        match = re.search(r"\b(fsync|rename|unlink)\((.*)\)\s+= (.*)", line)
        if not match:
            continue
        syscall, arguments, status = match.groups()
        counts[syscall] += 1
        if syscall == "fsync":
            path = re.fullmatch(r"\d+<([^>]+)>", arguments)
            assert path, line
            paths = [path[1]]
        else:
            paths = re.findall(r'"([^"]+)"', arguments)
            assert len(paths) == (2 if syscall == "rename" else 1), line
        result.append({"syscall": syscall, "paths": paths, "status": status,
                       "ordinal": counts[syscall], "line": line})
    return result


def mutations(calls, data):
    return [(index, call) for index, call in enumerate(calls)
            if call["syscall"] in {"rename", "unlink"}
            and Path(call["paths"][-1]) in {data / name for name in RECORDS}]


def assert_commit_order(calls, data, operation):
    changed = mutations(calls, data)
    expected = ([JOURNAL, RECEIPTS, LEDGER, RECEIPTS, JOURNAL]
                if operation == "transaction" else [LEDGER if operation == "ledger" else ROSTER])
    assert [str(Path(c["paths"][-1]).relative_to(data)) for _, c in changed] == expected
    for index, call in changed:
        target = Path(call["paths"][-1])
        assert call["status"] == "0", call
        if call["syscall"] == "rename":
            previous = calls[index - 1]
            assert previous["syscall"] == "fsync" and previous["status"] == "0"
            assert previous["paths"] == [call["paths"][0]] and previous["paths"][0].endswith(".tmp")
            assert Path(previous["paths"][0]).parent == target.parent
        following = calls[index + 1]
        assert following["syscall"] == "fsync" and following["status"] == "0"
        assert following["paths"] == [str(target.parent)], "Next operation preceded directory commit"
    return changed


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java", required=True)
    parser.add_argument("--plugin-jar", required=True, type=Path)
    parser.add_argument("--directory", required=True, type=Path)
    args = parser.parse_args()
    assert sys.platform.startswith("linux"), "Linux required"
    strace = shutil.which("strace")
    assert strace, "strace required"
    java = Path(shutil.which(args.java) or args.java).resolve(strict=True)
    plugin = args.plugin_jar.resolve(strict=True)
    directory = args.directory.resolve()
    directory.mkdir(parents=True, exist_ok=False)
    result_path = directory / "result.json"
    result = {"passed": False, "started_at": time.time(), "commands": [], "cases": [],
              "plugin_sha256": hashlib.sha256(plugin.read_bytes()).hexdigest(),
              "fixture_sha256": hashlib.sha256(FIXTURE.read_bytes()).hexdigest(),
              "script_sha256": hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
              "scope": "Packaged factory ledger, roster, receipts and WAL in owned Linux JVMs; "
                       "syscall failures, commit ordering and restart recovery. No physical power loss, "
                       "Minecraft UI, network delivery, performance or non-POSIX durability claim."}

    def checkpoint():
        result_path.write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n")

    def run(command, label):
        command = [str(value) for value in command]
        stdout, stderr = directory / f"{label}.stdout", directory / f"{label}.stderr"
        record = {"command": command, "stdout": stdout.name, "stderr": stderr.name}
        result["commands"].append(record)
        with stdout.open("xb") as out, stderr.open("xb") as err:
            process = subprocess.Popen(command, stdout=out, stderr=err, start_new_session=True)
            record["pid"] = process.pid
            checkpoint()
            try:
                record["returncode"] = process.wait(timeout=60)
            except BaseException:
                if process.poll() is None:
                    os.killpg(process.pid, signal.SIGKILL)
                process.wait()
                record["returncode"] = process.returncode
                raise
        checkpoint()
        assert record["returncode"] == 0, f"{label}: {stderr.read_text()}"
        return stdout.read_text().strip()

    classes = directory / "classes"
    base = [java, "-cp", os.pathsep.join((str(classes), str(plugin))),
            "dev.stargenesis.paper.FactoryStorageDurabilityProbe"]

    def probe(mode, operation, data, label, updated=True, injection=None):
        command = [*base, mode, operation, data, str(updated).lower()]
        trace = directory / f"{label}.strace"
        prefix = [strace, "-f", "-qq", "-yy", "-e", "trace=fsync,rename,renameat,renameat2,mkdir,unlink", "-o", trace]
        if injection:
            prefix += ["-e", "inject=" + injection]
        assert run([*prefix, *command], label) == f"PASS {mode} {operation}"
        return events(trace)

    def new_case(label):
        data = directory / label / "plugin"
        data.mkdir(parents=True)
        assert run([*base, "seed", "transaction", data, "false"], label + "-seed") == "PASS seed transaction"
        return data

    def archive_snapshot(data, label, stage):
        target = directory / label / stage
        target.mkdir()
        records = snapshot(data)
        for name, content in records.items():
            assert name in RECORDS, "Unexpected or temporary file"
            path = target / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(content)
        return {name: hashlib.sha256(content).hexdigest() for name, content in records.items()}

    try:
        run([java, "-version"], "java-version")
        run([strace, "--version"], "strace-version")
        run([java.with_name("javac"), "-cp", plugin, "-d", classes, FIXTURE], "compile")
        references = {}
        for operation in ["transaction", "ledger", "roster"]:
            label = operation + "-normal"
            data = new_case(label)
            before = snapshot(data)
            calls = probe("run", operation, data, label)
            changed = assert_commit_order(calls, data, operation)
            assert not any("(INJECTED)" in call["status"] for call in calls)
            references[operation] = (calls, changed, before, snapshot(data))
            records = archive_snapshot(data, label, "visible")
            probe("restart", operation, data, label + "-restart")
            assert snapshot(data) == references[operation][3]
            result["cases"].append({"name": label, "operation": operation, "passed": True, "records": records})
            checkpoint()

        scenarios = [("transaction", stage, boundary) for stage in range(5) for boundary in ["syscall", "directory"]]
        scenarios += [(op, 0, boundary) for op in ["ledger", "roster"] for boundary in ["syscall", "directory"]]
        scenarios += [("transaction", 0, boundary) for boundary in ["precommit", "file", "unsupported"]]
        for operation, stage, boundary in scenarios:
            label = f"{operation}-{stage}-{boundary}"
            calls, changed, before, after = references[operation]
            mutation_index, mutation = changed[stage]
            offset = {"syscall": 0, "directory": 1, "precommit": -2, "file": -1, "unsupported": 0}[boundary]
            target = calls[mutation_index + offset]
            retryable = boundary in {"precommit", "file", "unsupported"}
            injection = f'{target["syscall"]}:error={"EXDEV" if boundary == "unsupported" else "EIO"}:when={target["ordinal"]}'
            data = new_case(label)
            assert snapshot(data) == before
            actual = probe("retry" if retryable else "fence", operation, data, label, injection=injection)
            failed = [(i, c) for i, c in enumerate(actual) if "(INJECTED)" in c["status"]]
            assert len(failed) == 1, "Missing or repeated injection"
            failed_index, injected = failed[0]
            assert injected["syscall"] == target["syscall"] and injected["ordinal"] == target["ordinal"]
            assert ("EXDEV" if boundary == "unsupported" else "EIO") in injected["status"]
            # Match the intended record/directory even when temporary filenames differ.
            relative_target = str(Path(target["paths"][-1]).relative_to(directory / (operation + "-normal") / "plugin"))
            if boundary == "file":
                assert Path(injected["paths"][0]).parent == data / Path(relative_target).parent
                assert injected["paths"][0].endswith(".tmp")
            else:
                assert Path(injected["paths"][-1]) == data / relative_target, "Injected wrong commit boundary"
            if not retryable:
                assert not mutations(actual[failed_index + 1:], data), "Authoritative mutation after fencing"
                assert not any(c["syscall"] == "fsync" for c in actual[failed_index + 1:]), "Storage access after fencing"
            visible = archive_snapshot(data, label, "visible")
            updated = retryable or boundary == "directory"
            if operation != "transaction":
                assert snapshot(data) == (after if updated else before)
            restarted = probe("restart", operation, data, label + "-restart", updated=updated)
            assert [c["paths"] for c in restarted[:3]] == [[str(p)] for p in [data.parent, data, data / "factory-relay"]]
            assert all(c["syscall"] == "fsync" and c["status"] == "0" for c in restarted[:3])
            assert snapshot(data) == (after if operation == "transaction" or updated else before), "Recovery changed operation semantics"
            recovered = archive_snapshot(data, label, "recovered")
            result["cases"].append({"name": label, "operation": operation, "stage": stage,
                                    "boundary": boundary, "injection": injection, "injected": injected,
                                    "visible": visible, "recovered": recovered, "passed": True})
            checkpoint()
        result["passed"] = True
    except BaseException as failure:
        result["error"] = repr(failure)
        raise
    finally:
        result["finished_at"] = time.time()
        checkpoint()
    print(json.dumps({"passed": True, "cases": len(result["cases"]), "result": str(result_path)}))


if __name__ == "__main__":
    main()
