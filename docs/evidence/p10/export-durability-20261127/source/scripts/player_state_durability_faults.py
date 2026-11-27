"""Inject Linux fsync/rename errors into an owned JVM using the packaged personal-state store.

Requires strace with syscall fault injection. This is not a machine power-loss test.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import signal
import struct
import subprocess
import sys
import time


OWNER = "00000000-0000-0000-0000-000000000001"
ROOT = Path(__file__).resolve().parents[1]
FIXTURE = ROOT / "scripts/fixtures/PlayerStateDurabilityProbe.java"


def record_fields(path):
    """Decode the fixed SGPS fixture independently of the Java codec."""
    encoded = path.read_bytes()
    body = encoded[:-32]
    assert hashlib.sha256(body).digest() == encoded[-32:], "Invalid SGPS checksum"
    assert struct.unpack_from(">IIQQ", body) == (0x53475053, 1, 0, 1), "Wrong format or owner"
    offset = 24

    def utf():
        nonlocal offset
        size, = struct.unpack_from(">H", body, offset)
        offset += 2
        text = body[offset:offset + size].decode("ascii")
        assert len(text) == size
        offset += size
        return text

    assert utf() == "program", "Wrong domain"
    count, = struct.unpack_from(">I", body, offset)
    offset += 4
    assert count == 2, "Wrong field count"
    fields = {}
    for _ in range(count):
        key = utf()
        size, = struct.unpack_from(">I", body, offset)
        offset += 4
        assert key not in fields and size == 1, "Invalid fixture field"
        fields[key] = list(body[offset:offset + size])
        offset += size
    assert offset == len(body) and set(fields) == {"draft", "saved"}
    return fields


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java", required=True)
    parser.add_argument("--plugin-jar", required=True, type=Path)
    parser.add_argument("--directory", required=True, type=Path)
    args = parser.parse_args()
    assert sys.platform.startswith("linux"), "Requires Linux syscall injection"
    strace = shutil.which("strace")
    assert strace, "Install strace before running this probe"
    java = Path(shutil.which(args.java) or args.java).resolve()
    javac = java.with_name("javac")
    plugin = args.plugin_jar.resolve(strict=True)
    directory = args.directory.resolve()
    directory.mkdir(parents=True, exist_ok=False)
    result_path = directory / "result.json"
    result = {
        "passed": False, "started_at": time.time(), "commands": [], "cases": [],
        "plugin_sha256": hashlib.sha256(plugin.read_bytes()).hexdigest(),
        "script_sha256": hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
        "fixture_sha256": hashlib.sha256(FIXTURE.read_bytes()).hexdigest(),
        "scope": "Real Linux syscall errors in owned JVMs using the packaged store; no Minecraft players, "
                 "machine crash, physical power loss or non-POSIX durability claim.",
    }

    def checkpoint():
        result_path.write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n")

    def run(command, label):
        command = [str(arg) for arg in command]
        stdout = directory / f"{label}.stdout"
        stderr = directory / f"{label}.stderr"
        entry = {"command": command, "stdout": stdout.name, "stderr": stderr.name}
        result["commands"].append(entry)
        with stdout.open("wb") as out, stderr.open("wb") as err:
            process = subprocess.Popen(command, stdout=out, stderr=err, start_new_session=True)
            entry["pid"] = process.pid
            checkpoint()
            try:
                entry["returncode"] = process.wait(timeout=60)
            except BaseException:
                os.killpg(process.pid, signal.SIGKILL)
                process.wait()
                entry["returncode"] = process.returncode
                raise
        checkpoint()
        assert entry["returncode"] == 0, f"{label} failed: {stderr.read_text()}"
        return stdout.read_text()

    classes = directory / "classes"
    classes.mkdir()
    base = [java, "-cp", os.pathsep.join((str(classes), str(plugin))),
            "dev.stargenesis.paper.PlayerStateDurabilityProbe"]

    try:
        run([java, "-version"], "java-version")
        run([strace, "--version"], "strace-version")
        run([javac, "-cp", plugin, "-d", classes, FIXTURE], "compile")
        # First prove the syscall ordering. Injection ordinals are checked against the actual paths below.
        cases = [
            ("normal", "write", None, None, 2),
            ("new-parent-retry", "retry-write", None, "fsync:error=EIO:when=1", 2),
            ("pre-rename-retry", "retry-write", 1, "fsync:error=EIO:when=4", 2),
            ("file-sync-retry", "retry-write", 1, "fsync:error=EIO:when=5", 2),
            ("rename-fence", "fence", 1, "rename:error=EIO:when=1", 1),
            ("post-rename-fence", "fence", 1, "fsync:error=EIO:when=6", 2),
            ("first-commit-fence", "fence", None, "fsync:error=EIO:when=6", 2),
            ("recovery-read-retry", "retry-read", 2, "fsync:error=EIO:when=4", 2),
        ]
        for name, mode, seed, injection, expected in cases:
            case = directory / name
            case.mkdir()
            data = case / "plugin"
            player = data / "player-state" / OWNER
            target = player / "program.state"
            if seed is not None:
                run([*base, "write", data, seed], f"{name}-seed")
            trace = directory / f"{name}.strace"
            command = [strace, "-f", "-qq", "-yy", "-e", "trace=fsync,rename,renameat,renameat2,mkdir,unlink",
                       "-o", trace]
            if injection:
                command += ["-e", f"inject={injection}"]
            command += [*base, mode, data, 2]
            assert run(command, name).strip() == f"PASS {mode} 2"
            raw = trace.read_text()
            assert "<unfinished ...>" not in raw and "resumed>" not in raw, "Unexpected interleaved traced syscalls"
            syncs = re.findall(r"fsync\(\d+<([^>]+)>\)\s+= ([^\n]+)", raw)
            injected = [line for line in raw.splitlines() if "(INJECTED)" in line]
            assert len(injected) == (1 if injection else 0), "Fault was not injected exactly once"
            assert all(status == "0" or "EIO" in status and "(INJECTED)" in status for _, status in syncs)
            if name == "normal":
                assert len(syncs) == 6
                assert [p for p, _ in syncs[:4]] == [str(case), str(data), str(data / "player-state"), str(player)]
                assert Path(syncs[4][0]).parent == player and syncs[4][0].endswith(".tmp")
                assert syncs[5] == (str(player), "0")
                assert raw.index("rename(") > raw.index("fsync(", raw.index(syncs[4][0]) - 10)
                assert raw.rindex("fsync(") > raw.index("rename(")
            elif injection.startswith("fsync"):
                injected_syncs = [(p, status) for p, status in syncs if "(INJECTED)" in status]
                assert len(injected_syncs) == 1
                failed_path = Path(injected_syncs[0][0])
                expected_path = case if name == "new-parent-retry" else player
                if name == "file-sync-retry":
                    assert failed_path.parent == player and failed_path.name.endswith(".tmp")
                else:
                    assert failed_path == expected_path, "Injected an unrelated fsync"
            else:
                assert "rename(" in injected[0] and str(target) in injected[0] and "EIO" in injected[0]
            if mode == "fence":
                assert len(syncs) == (5 if name == "rename-fence" else 6), "Fenced operations reached filesystem sync"
                assert not (data / "player-state" / "00000000-0000-0000-0000-000000000002").exists()
            fields = record_fields(target)
            assert fields == {"draft": [expected], "saved": [expected + 10]}, "Independent on-disk state mismatch"
            assert sorted(path.name for path in player.iterdir()) == ["program.state"], "Temporary file leaked"
            before = target.read_bytes()
            assert run([*base, "read", data, expected], f"{name}-restart").strip() == f"PASS read {expected}"
            assert target.read_bytes() == before, "Recovery rewrote the checkpoint"
            result["cases"].append({
                "name": name, "passed": True, "injection": injection, "fsync_count": len(syncs),
                "trace": trace.name, "record": str(target.relative_to(directory)),
                "record_sha256": hashlib.sha256(before).hexdigest(), "fields": fields,
            })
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
