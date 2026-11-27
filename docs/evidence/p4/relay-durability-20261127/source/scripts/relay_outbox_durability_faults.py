"""Inject Linux I/O errors into packaged protocol, factory and arena source outboxes.

Requires strace with syscall injection. Uses owned JVMs and raw bounded fixture bytes;
does not test network delivery, Minecraft feedback or physical power loss.
"""
import argparse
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
FIXTURE = ROOT / "scripts/fixtures/RelayOutboxDurabilityProbe.java"
OLD = "00000000-0000-0000-0000-000000000001"
TARGET = "00000000-0000-0000-0000-000000000002"
CASES = [
    ("normal", "create", None, None, True),
    ("precommit-retry", "retry-create", "seed-old", "fsync:error=EIO:when=4", True),
    ("file-sync-retry", "retry-create", "seed-old", "fsync:error=EIO:when=5", True),
    ("rename-fence", "fence-create", "seed-old", "rename:error=EIO:when=1", False),
    ("post-rename-fence", "fence-create", "seed-old", "fsync:error=EIO:when=6", True),
    ("unlink-fence", "fence-delete", "seed-both", "unlink:error=EIO:when=1", True),
    ("post-unlink-fence", "fence-delete", "seed-both", "fsync:error=EIO:when=5", False),
    ("exact-retry", "retry-exact", "seed-both", "fsync:error=EIO:when=4", True),
    ("read-retry", "retry-read", "seed-both", "fsync:error=EIO:when=4", True),
    ("nested-parent-retry", "retry-create", None, "fsync:error=EIO:when=2", True),
]


def packet(domain, identity):
    return f"relay-durability:{domain}:{identity}\n".encode("ascii")


def syncs(raw):
    assert "<unfinished ...>" not in raw and "resumed>" not in raw, "Interleaved syscalls"
    result = re.findall(r"fsync\(\d+<([^>]+)>\)\s+= ([^\n]+)", raw)
    assert all(status == "0" or "EIO" in status and "(INJECTED)" in status for _, status in result)
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java", required=True)
    parser.add_argument("--plugin-jar", required=True, type=Path)
    parser.add_argument("--directory", required=True, type=Path)
    parser.add_argument("--resume", action="store_true", help="Resume an interrupted batch, preserving incomplete attempts")
    args = parser.parse_args()
    assert sys.platform.startswith("linux"), "Requires Linux"
    strace = shutil.which("strace")
    assert strace, "Requires strace"
    java = Path(shutil.which(args.java) or args.java).resolve(strict=True)
    javac = java.with_name("javac")
    plugin = args.plugin_jar.resolve(strict=True)
    directory = args.directory.resolve()
    directory.mkdir(parents=True, exist_ok=args.resume)
    result_path = directory / "result.json"
    result = {"passed": False, "started_at": time.time(), "commands": [], "cases": [],
              "plugin_sha256": hashlib.sha256(plugin.read_bytes()).hexdigest(),
              "script_sha256": hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
              "fixture_sha256": hashlib.sha256(FIXTURE.read_bytes()).hexdigest(),
              "scope": "Linux syscall injection into owned JVMs using actual packaged source outboxes. "
                       "Raw bounded fixture bytes; no network delivery, Minecraft feedback, physical power loss "
                       "or non-POSIX directory durability claim."}
    if args.resume:
        previous = json.loads(result_path.read_text())
        assert not previous["passed"], "Batch already passed"
        assert previous["plugin_sha256"] == result["plugin_sha256"]
        assert previous["fixture_sha256"] == result["fixture_sha256"], "Cannot reuse classes for a changed fixture"
        previous.setdefault("resumes", []).append({"at": time.time(), "previous_error": previous.get("error"),
            "previous_script_sha256": previous["script_sha256"], "script_sha256": result["script_sha256"]})
        previous["script_sha256"] = result["script_sha256"]
        previous.pop("error", None)
        previous.pop("finished_at", None)
        result = previous

    def checkpoint():
        result_path.write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n")

    def run(command, label):
        command = [str(arg) for arg in command]
        stdout, stderr = directory / f"{label}.stdout", directory / f"{label}.stderr"
        entry = {"command": command, "stdout": stdout.name, "stderr": stderr.name}
        result["commands"].append(entry)
        with stdout.open("xb") as out, stderr.open("xb") as err:
            process = subprocess.Popen(command, stdout=out, stderr=err, start_new_session=True)
            entry["pid"] = process.pid
            checkpoint()
            try:
                entry["returncode"] = process.wait(timeout=60)
            except BaseException:
                if process.poll() is None:
                    os.killpg(process.pid, signal.SIGKILL)
                process.wait()
                entry["returncode"] = process.returncode
                raise
        checkpoint()
        assert entry["returncode"] == 0, f"{label} failed: {stderr.read_text()}"
        return stdout.read_text()

    classes = directory / "classes"
    classes.mkdir(exist_ok=args.resume)
    base = [java, "-cp", os.pathsep.join((str(classes), str(plugin))),
            "dev.stargenesis.paper.RelayOutboxDurabilityProbe"]

    def traced(trace, command, injection=None):
        prefix = [strace, "-f", "-qq", "-yy", "-e", "trace=fsync,rename,renameat,renameat2,mkdir,unlink", "-o", trace]
        if injection:
            prefix += ["-e", f"inject={injection}"]
        return [*prefix, *command]

    try:
        if not args.resume:
            run([java, "-version"], "java-version")
            run([strace, "--version"], "strace-version")
            run([javac, "-cp", plugin, "-d", classes, FIXTURE], "compile")
        else:
            assert all(any(c["stdout"] == label + ".stdout" and c.get("returncode") == 0
                           for c in result["commands"]) for label in ["java-version", "strace-version", "compile"])
        for domain in ["protocol", "factory", "arena"]:
            for name, mode, seed, injection, present in CASES:
                if any(c["domain"] == domain and c["name"] == name and c["passed"] for c in result["cases"]):
                    continue
                label = f"{domain}-{name}"
                case = directory / label
                if args.resume and case.exists():
                    prior = directory / "previous-attempts" / (label + "-" + str(len(result["resumes"])))
                    prior.mkdir(parents=True, exist_ok=False)
                    for path in [case, *directory.glob(label + ".*"), *directory.glob(label + "-*.*")]:
                        shutil.move(str(path), prior / path.name)
                    for command in result["commands"]:
                        for stream in ["stdout", "stderr"]:
                            if (prior / command[stream]).is_file():
                                command[stream] = str((prior / command[stream]).relative_to(directory))
                    checkpoint()
                case.mkdir()
                data = case / ("new/parent/plugin" if name == "nested-parent-retry" else "plugin")
                if name != "nested-parent-retry":
                    data.mkdir()
                outbox = data / (domain + "-relay") / "outbox"
                target = outbox / (TARGET + ".bin")
                if seed:
                    assert run([*base, domain, seed, data], label + "-seed").strip() == f"PASS {domain} {seed}"
                before_stat = target.stat() if target.exists() else None
                trace = directory / (label + ".strace")
                assert run(traced(trace, [*base, domain, mode, data], injection), label).strip() == f"PASS {domain} {mode}"
                raw = trace.read_text()
                calls = syncs(raw)
                injected = [line for line in raw.splitlines() if "(INJECTED)" in line]
                assert len(injected) == (1 if injection else 0), "Fault not injected exactly once"
                if name == "normal":
                    assert len(calls) == 6
                    assert [p for p, _ in calls[:4]] == [str(case), str(data), str(outbox.parent), str(outbox)]
                    assert Path(calls[4][0]).parent == outbox and calls[4][0].endswith(".tmp")
                    assert calls[5] == (str(outbox), "0")
                    assert raw.index(calls[4][0]) < raw.index("rename(") < raw.rindex("fsync(")
                elif injection.startswith("fsync"):
                    failed = [(Path(p), status) for p, status in calls if "(INJECTED)" in status]
                    assert len(failed) == 1
                    failed_path = failed[0][0]
                    if name == "file-sync-retry":
                        assert failed_path.parent == outbox and failed_path.name.endswith(".tmp")
                    else:
                        assert failed_path == (case if name == "nested-parent-retry" else outbox), "Unrelated sync injected"
                else:
                    syscall = injection.split(":")[0]
                    assert syscall + "(" in injected[0] and str(target) in injected[0] and "EIO" in injected[0]
                expected_syncs = {"normal": 6, "precommit-retry": 10, "file-sync-retry": 11,
                                  "rename-fence": 5, "post-rename-fence": 6, "unlink-fence": 4,
                                  "post-unlink-fence": 5, "exact-retry": 8, "read-retry": 8,
                                  "nested-parent-retry": 10}
                assert len(calls) == expected_syncs[name], (label, len(calls))
                if name.startswith("post-"):
                    operation = "rename(" if name == "post-rename-fence" else "unlink("
                    assert raw.index(operation) < raw.index(injected[0]), "Wrong side of commit"
                if name in ["exact-retry", "read-retry"]:
                    assert not any(("rename(" in line or "unlink(" in line) and f'"{outbox}/' in line
                                   for line in raw.splitlines()), "Recovery mutated outbox records"
                    assert (target.stat().st_ino, target.stat().st_mtime_ns) == (before_stat.st_ino, before_stat.st_mtime_ns)
                if name == "nested-parent-retry":
                    failure_index = raw.index(injected[0])
                    assert raw.index(f'mkdir("{case / "new"}"') < failure_index
                    assert raw.index(f'mkdir("{case / "new/parent"}"') > failure_index
                    assert any(p == str(case) and status == "0" for p, status in calls[2:]), "Parent barrier not retried"
                expected = {OLD: packet(domain, OLD)} if seed else {}
                if present:
                    expected[TARGET] = packet(domain, TARGET)
                actual = {p.stem: p.read_bytes() for p in outbox.iterdir()}
                assert actual == expected, "Independent disk bytes mismatch or leaked temporary file"
                recovery = directory / (label + "-restart.strace")
                assert run(traced(recovery, [*base, domain, "verify", data, str(bool(seed)).lower(), str(present).lower()]),
                           label + "-restart").strip() == f"PASS {domain} verify"
                recovered = syncs(recovery.read_text())
                assert recovered == [(str(p), "0") for p in [data.parent, data, outbox.parent, outbox]]
                assert {p.stem: p.read_bytes() for p in outbox.iterdir()} == expected, "Restart changed records"
                result["cases"].append({"domain": domain, "name": name, "passed": True, "injection": injection,
                    "fsync_count": len(calls), "trace": trace.name, "restart_trace": recovery.name,
                    "outbox": str(outbox.relative_to(directory)), "target_present": present, "old_present": bool(seed),
                    "records": {identity: hashlib.sha256(payload).hexdigest() for identity, payload in expected.items()}})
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
