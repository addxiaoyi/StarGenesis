"""Exercise only Windows ownership/cleanup using bounded -S -B Python children."""
from __future__ import annotations

import argparse
from contextlib import contextmanager
import ctypes
from ctypes import wintypes
import json
import os
from pathlib import Path
import shutil
import sys
import time

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parent))
import run as runner


WORK = Path(__file__).resolve().parent
TEMPORARY = WORK / ("test process ownership " + str(os.getpid()))
NATIVE_RESOURCES = runner.resource_snapshot
REPORT = {"startedAt": runner.now(), "passed": False, "javaOrMavenStarted": False,
          "minimumLaunchPhysicalMiB": 768, "minimumLaunchCommitMiB": 256,
          "minimumRunningPhysicalMiB": 384, "minimumRunningCommitMiB": 192,
          "maximumOwnedPythonProcessesIncludingTestDriver": 3, "peakObservedOwnedProcessesIncludingTestDriver": 1,
          "maximumOwnedJobProcesses": 4, "maximumOwnedJobConsoleHosts": 2,
          "peakObservedOwnedPythonProcessesIncludingTestDriver": 1, "peakObservedOwnedJobConsoleHosts": 0,
          "ownedProcessObservations": [],
          "minimumObservedPhysicalMiB": None, "minimumObservedCommitMiB": None,
          "driverSha256": runner.sha(WORK / "run.py"), "testDriverSha256": runner.sha(Path(__file__)), "cases": []}


class ResourcesUnavailable(RuntimeError):
    pass


class NativeCasesBlocked(RuntimeError):
    pass


def owned_process_snapshot(process, profile="python"):
    owned = process.owned_pids()
    table = runner.processes()
    python_name = Path(sys.executable).name.casefold()
    root_name = python_name if profile == "python" else "cmd.exe"
    entries = []
    python_pids, command_pids, console_pids, unclassified_pids = set(), set(), set(), set()
    for pid in sorted(owned):
        entry = {"pid": pid, **table.get(pid, {"name": "not-present-in-snapshot"})}
        name = entry["name"].casefold()
        if name == "not-present-in-snapshot" and pid == process.pid and process.process is not None:
            exit_code = process.poll()
            if exit_code is not None:
                entry.update(exitedRootVerifiedByHandle=True, rootExitCode=exit_code, expectedRootExecutable=root_name)
                name = root_name
        if name == python_name:
            python_pids.add(pid)
        elif name == "cmd.exe" and profile == "cmd" and pid == process.pid:
            command_pids.add(pid)
        elif name == "conhost.exe":
            console_pids.add(pid)
        else:
            unclassified_pids.add(pid)
        entries.append(entry)
    inventory = {"jobRootPid": process.pid, "profile": profile, "owned": entries,
                 "pythonPids": sorted(python_pids), "commandPids": sorted(command_pids),
                 "consoleHostPids": sorted(console_pids), "unclassifiedPids": sorted(unclassified_pids)}
    console_owner_pids = set(python_pids)
    if (profile == "python" and process.pid not in owned and len(owned) == len(console_pids) == 1
            and entries[0].get("parent") == process.pid and process.process is not None):
        exit_code = process.poll()
        if exit_code is not None:
            console_owner_pids.add(process.pid)
            inventory["exitedRootConsoleOwner"] = {"pid": process.pid, "exitCode": exit_code,
                                                   "verifiedByHandle": True}
    if not REPORT["ownedProcessObservations"] or REPORT["ownedProcessObservations"][-1] != inventory:
        REPORT["ownedProcessObservations"].append(inventory)
    REPORT["peakObservedOwnedProcessesIncludingTestDriver"] = max(
        REPORT["peakObservedOwnedProcessesIncludingTestDriver"], len(owned) + 1)
    REPORT["peakObservedOwnedPythonProcessesIncludingTestDriver"] = max(
        REPORT["peakObservedOwnedPythonProcessesIncludingTestDriver"], len(python_pids) + 1)
    REPORT["peakObservedOwnedJobConsoleHosts"] = max(REPORT["peakObservedOwnedJobConsoleHosts"], len(console_pids))
    evidence = json.dumps(inventory)
    assert profile in ("python", "cmd"), "Unknown process inventory profile: " + evidence
    assert os.getpid() not in owned, "The test driver must remain outside its child's job: " + evidence
    assert not unclassified_pids, "Job contained an unknown or unverified executable: " + evidence
    assert len(owned) <= REPORT["maximumOwnedJobProcesses"], "Job exceeded its total process bound: " + evidence
    if profile == "python":
        assert len(python_pids) <= 2, "Job exceeded two Python processes: " + evidence
        assert len(console_pids) <= len(console_owner_pids), "Job exceeded one console host per Python process: " + evidence
        assert all(entry.get("parent") in console_owner_pids for entry in entries if entry["pid"] in console_pids), (
            "Console host parent was not a job-owned Python process: " + evidence)
    else:
        assert not python_pids and len(command_pids) <= 1, "Command quoting case exceeded its root-only bound: " + evidence
        assert len(console_pids) <= len(command_pids), "Command quoting case exceeded one console host: " + evidence
        assert all(entry.get("parent") == process.pid for entry in entries if entry["pid"] in console_pids), (
            "Command console host did not belong to the job root: " + evidence)
    return inventory


def check_resources(launch=False, process=None, profile="python"):
    sample = NATIVE_RESOURCES(WORK)
    for name, key in (("minimumObservedPhysicalMiB", "physicalMiB"), ("minimumObservedCommitMiB", "commitMiB")):
        REPORT[name] = sample[key] if REPORT[name] is None else min(REPORT[name], sample[key])
    physical = REPORT["minimumLaunchPhysicalMiB" if launch else "minimumRunningPhysicalMiB"]
    commit = REPORT["minimumLaunchCommitMiB" if launch else "minimumRunningCommitMiB"]
    if sample["physicalMiB"] < physical or sample["commitMiB"] < commit or sample["diskMiB"] < 256:
        raise ResourcesUnavailable(json.dumps(sample))
    if process is not None and process.job is not None:
        owned_process_snapshot(process, profile)
    return sample


def wait_for(predicate, process, timeout=4, profile="python"):
    deadline = time.monotonic() + timeout
    while True:
        check_resources(process=process, profile=profile)
        value = predicate()
        if value:
            return value
        if time.monotonic() >= deadline:
            raise TimeoutError("Bounded test condition was not observed")
        time.sleep(0.05)


@contextmanager
def replace(target, name, value):
    original = getattr(target, name)
    setattr(target, name, value)
    try:
        yield
    finally:
        setattr(target, name, original)


@contextmanager
def launch(code, name):
    check_resources(launch=True)
    process = None
    with (TEMPORARY / (name + ".log")).open("x", encoding="utf-8") as log:
        try:
            process = runner.WindowsJobProcess([sys.executable, "-S", "-B", "-c", code], TEMPORARY, os.environ.copy(), log)
            yield process
        finally:
            if process is not None and process.job is not None:
                cleanup = runner.stop_owned(process)
                if not cleanup["jobEmptyVerified"]:
                    raise AssertionError("Test finally cleanup was not verified: " + json.dumps(cleanup))


def native_normal_exit():
    with launch("raise SystemExit(7)", "normal") as process:
        wait_for(lambda: process.poll() is not None and process.active_processes() == 0, process)
        cleanup = runner.stop_owned(process)
    assert cleanup["exitCode"] == 7 and cleanup["jobEmptyVerified"], cleanup
    assert cleanup["jobActiveProcessesBeforeCleanup"] == 0 and not cleanup["jobTerminationRequested"], cleanup
    return cleanup


def native_cmd_quoting():
    check_resources(launch=True)
    script = TEMPORARY / "command with spaces.cmd"
    script.write_text("@echo %~1\n@exit /b 7\n", encoding="ascii")
    process = None
    log_path = TEMPORARY / "cmd.log"
    with log_path.open("x", encoding="utf-8") as log:
        try:
            process = runner.WindowsJobProcess([str(script), "argument with spaces"], TEMPORARY, os.environ.copy(), log)
            wait_for(lambda: process.poll() is not None, process, profile="cmd")
            cleanup = runner.stop_owned(process)
        finally:
            if process is not None and process.job is not None:
                runner.stop_owned(process)
    assert cleanup["exitCode"] == 7 and cleanup["jobEmptyVerified"], cleanup
    assert log_path.read_text(encoding="utf-8").strip() == "argument with spaces"
    return cleanup


def native_orphaned_grandchild():
    marker = TEMPORARY / "grandchild.pid"
    grandchild = "import os,time;open(" + repr(str(marker)) + ",'w').write(str(os.getpid()));time.sleep(8)"
    code = ("import subprocess,sys,time;from pathlib import Path;"
            "subprocess.Popen([sys.executable,'-S','-B','-c'," + repr(grandchild)
            + "],creationflags=subprocess.CREATE_NO_WINDOW);"
            "marker=Path(" + repr(str(marker)) + ");deadline=time.monotonic()+3\n"
            "while not marker.exists() and time.monotonic()<deadline: time.sleep(0.025)\n"
            "raise SystemExit(0 if marker.exists() else 9)")
    with launch(code, "orphan") as process:
        wait_for(lambda: marker.exists() and process.poll() is not None, process)
        grandchild_pid = int(marker.read_text(encoding="ascii"))
        assert grandchild_pid in process.owned_pids(), "Grandchild was not inherited into the job"
        active = process.active_processes()
        inventory = owned_process_snapshot(process)
        assert inventory["pythonPids"] == [grandchild_pid], "Unexpected surviving Python ownership: " + json.dumps(inventory)
        assert all(entry.get("parent") == grandchild_pid for entry in inventory["owned"]
                   if entry["pid"] in inventory["consoleHostPids"]), "Unexpected surviving console ownership: " + json.dumps(inventory)
        assert active == len(inventory["owned"]), "Job accounting did not match verified surviving processes: " + json.dumps(inventory)
        before_cleanup = {"activeProcesses": active, "inventory": inventory, "processIdentities": []}
        kernel = process.kernel
        signatures = {
            "OpenProcess": ([wintypes.DWORD, wintypes.BOOL, wintypes.DWORD], wintypes.HANDLE),
            "IsProcessInJob": ([wintypes.HANDLE, wintypes.HANDLE, ctypes.POINTER(wintypes.BOOL)], wintypes.BOOL),
            "GetProcessTimes": ([wintypes.HANDLE, *[ctypes.POINTER(wintypes.FILETIME)] * 4], wintypes.BOOL),
        }
        for name, (arguments, result) in signatures.items():
            method = getattr(kernel, name)
            method.argtypes, method.restype = arguments, result

        def creation_filetime(handle):
            created, exited, kernel_time, user_time = (wintypes.FILETIME() for unused in range(4))
            if not kernel.GetProcessTimes(handle, ctypes.byref(created), ctypes.byref(exited),
                                          ctypes.byref(kernel_time), ctypes.byref(user_time)):
                raise ctypes.WinError(ctypes.get_last_error())
            return str((created.dwHighDateTime << 32) | created.dwLowDateTime)

        captured_handles = {}
        handle_wait = {"timeoutSeconds": 4, "processes": []}
        try:
            for entry in inventory["owned"]:
                handle = kernel.OpenProcess(0x101000, False, entry["pid"])
                if not handle:
                    raise ctypes.WinError(ctypes.get_last_error())
                captured_handles[entry["pid"]] = handle
                in_job = wintypes.BOOL()
                if not kernel.IsProcessInJob(handle, process.job, ctypes.byref(in_job)):
                    raise ctypes.WinError(ctypes.get_last_error())
                assert in_job.value, "Captured process was not in the owned job: " + json.dumps(entry)
                identity = {"pid": entry["pid"], "creationFileTime": creation_filetime(handle), "jobMembershipVerified": True}
                before_cleanup["processIdentities"].append(identity)
                assert process.native.WaitForSingleObject(handle, 0) == process.native.WAIT_TIMEOUT, (
                    "Captured survivor had already exited before cleanup: " + json.dumps(identity))
            cleanup = runner.stop_owned(process)
            assert cleanup["exitCode"] == 0 and cleanup["jobEmptyVerified"], cleanup
            assert cleanup["jobActiveProcessesBeforeCleanup"] == active and cleanup["jobTerminationRequested"], cleanup
            started = time.monotonic()
            deadline = started + handle_wait["timeoutSeconds"]
            for identity in before_cleanup["processIdentities"]:
                remaining_ms = max(0, int((deadline - time.monotonic()) * 1000))
                status = process.native.WaitForSingleObject(captured_handles[identity["pid"]], remaining_ms)
                handle_wait["processes"].append({**identity, "waitStatus": status})
                assert status == process.native.WAIT_OBJECT_0, (
                    "Original job process termination was not confirmed by handle: " + json.dumps(handle_wait))
            handle_wait["elapsedSeconds"] = time.monotonic() - started
        finally:
            close_errors = []
            for pid, handle in captured_handles.items():
                try:
                    process.native.CloseHandle(handle)
                except OSError as failure:
                    close_errors.append({"pid": pid, "error": str(failure)})
            if close_errors:
                raise AssertionError("Captured process handles did not close: " + json.dumps(close_errors))
    assert cleanup["exitCode"] == 0 and cleanup["jobEmptyVerified"], cleanup
    inventory_exit = {"timeoutSeconds": 4, "pollIntervalSeconds": 0.05, "observations": 0, "lastObserved": []}
    started = time.monotonic()
    deadline = started + inventory_exit["timeoutSeconds"]
    while True:
        remaining = runner.processes()
        pending = []
        observed = []
        for identity in before_cleanup["processIdentities"]:
            pid = identity["pid"]
            if pid not in remaining:
                observed.append({**identity, "state": "absent"})
                continue
            handle = kernel.OpenProcess(0x101000, False, pid)
            if not handle:
                error = ctypes.get_last_error()
                if error != 87:
                    raise ctypes.WinError(error)
                observed.append({**identity, "state": "exited-after-snapshot", "openError": error})
                pending.append(pid)
                continue
            try:
                current_creation = creation_filetime(handle)
            finally:
                process.native.CloseHandle(handle)
            reused = current_creation != identity["creationFileTime"]
            observed.append({**identity, "state": "pid-reused" if reused else "original-identity-present",
                             "observedCreationFileTime": current_creation})
            if not reused:
                pending.append(pid)
        inventory_exit.update(observations=inventory_exit["observations"] + 1, lastObserved=observed,
                              elapsedSeconds=time.monotonic() - started)
        if not pending:
            break
        assert time.monotonic() < deadline, (
            "Original job process identities remained after bounded cleanup verification: " + json.dumps(inventory_exit))
        time.sleep(min(inventory_exit["pollIntervalSeconds"], max(0, deadline - time.monotonic())))
    return dict(cleanup, grandchildPid=grandchild_pid, verifiedBeforeCleanup=before_cleanup,
                handleTermination=handle_wait, finalProcessInventory=inventory_exit, outsideTestDriverSurvived=True)


def native_kill_on_job_close():
    duplicate = None
    with launch("import time;time.sleep(8)", "close") as process:
        check_resources(process=process)
        current = process.native.GetCurrentProcess()
        duplicate = process.native.DuplicateHandle(current, process.process, current, 0, False,
                                                   process.native.DUPLICATE_SAME_ACCESS)
        try:
            process.close()
            status = process.native.WaitForSingleObject(duplicate, 4000)
            assert status == process.native.WAIT_OBJECT_0, "Closing the last job handle did not terminate its process"
            exit_code = process.native.GetExitCodeProcess(duplicate)
            assert exit_code != 259, "Process remained active after job close"
        finally:
            process.native.CloseHandle(duplicate)
    return {"jobCloseTerminatedOwnedProcess": True, "exitCode": exit_code, "outsideTestDriverSurvived": True}


def native_suspended_failure(method_name):
    check_resources(launch=True)
    import _winapi

    marker = TEMPORARY / (method_name + ".executed")
    marker_code = "open(" + repr(str(marker)) + ",'w').write('unexpected execution')"
    native_loader, native_create = ctypes.WinDLL, _winapi.CreateProcess
    observed = {"pid": None, "process": None, "injectionReached": False}

    def captured_create(*arguments):
        value = native_create(*arguments)
        current = _winapi.GetCurrentProcess()
        observed.update(pid=value[2], process=_winapi.DuplicateHandle(
            current, value[0], current, 0, False, _winapi.DUPLICATE_SAME_ACCESS))
        return value

    class KernelProxy:
        def __init__(self, *arguments, **keywords):
            self.original = native_loader(*arguments, **keywords)

            def failed(*unused):
                observed["injectionReached"] = True
                ctypes.set_last_error(5)
                return 0 if method_name == "AssignProcessToJobObject" else 0xffffffff

            setattr(self, method_name, failed)

        def __getattr__(self, name):
            return getattr(self.original, name)

    try:
        with (TEMPORARY / (method_name + ".log")).open("x", encoding="utf-8") as log:
            with replace(ctypes, "WinDLL", KernelProxy), replace(_winapi, "CreateProcess", captured_create):
                try:
                    process = runner.WindowsJobProcess([sys.executable, "-S", "-B", "-c", marker_code],
                                                       TEMPORARY, os.environ.copy(), log)
                except OSError:
                    pass
                else:
                    runner.stop_owned(process)
                    raise AssertionError("Injected launch failure was accepted")
        assert observed["injectionReached"] and observed["process"] is not None, observed
        assert _winapi.WaitForSingleObject(observed["process"], 4000) == _winapi.WAIT_OBJECT_0
        assert not marker.exists(), "The suspended process executed before successful assignment/resume"
        return {"pid": observed["pid"], "injectionReached": True, "noChildCodeExecuted": True, "ownedProcessExited": True}
    finally:
        if observed["process"] is not None:
            _winapi.CloseHandle(observed["process"])


class FakeProcess:
    def __init__(self, command, source, environment, log):
        self.pid, self.process, self.alive, self.active, self.closed = 100, 1, False, 0, False

    def poll(self):
        return None if self.alive else 0

    def wait(self, timeout):
        assert not self.alive
        return 0

    def release_root(self):
        self.process = None

    def owned_pids(self):
        return {self.pid} if self.alive else set()

    def active_processes(self):
        return self.active

    def terminate(self):
        self.alive, self.active = False, 0

    def close(self):
        self.closed = True
        self.release_root()


def pure_prelaunch_denial():
    def forbidden(*unused):
        raise AssertionError("Resource-denied batch attempted to create a process")

    observed = []
    for physical, commit, disk, table in ((999, 1000, 1024, {}), (1000, 999, 1024, {}),
                                          (1000, 1000, 1023, {}),
                                          (1000, 1000, 1024, {99: {"name": "java.exe", "parent": 0}})):
        sample = {"physicalMiB": physical, "commitMiB": commit, "diskMiB": disk}
        with replace(runner, "resource_snapshot", lambda unused: sample), replace(runner, "processes", lambda: table):
            with replace(runner, "WindowsJobProcess", forbidden):
                result = runner.run_guarded([], WORK, {}, None)
        assert result["exitCode"] is None and result["resourceGuard"]["aborted"], result
        observed.append(result["resourceGuard"])
    return {"noProcessCreatedInAllDenials": True, "denials": observed}


def pure_cleanup_accounting_failure():
    process = FakeProcess([], WORK, {}, None)

    def failed():
        raise OSError("injected job accounting failure")

    process.active_processes = failed
    cleanup = runner.stop_owned(process)
    assert not cleanup["jobEmptyVerified"] and cleanup["jobCleanupErrors"] and process.closed, cleanup
    cleanup["fastExitConsoleAccounting"] = pure_fast_exit_console_accounting()
    return cleanup


def pure_fast_exit_console_accounting():
    process = FakeProcess([], WORK, {}, None)
    console = {"name": "conhost.exe", "parent": process.pid}
    report_keys = ("ownedProcessObservations", "peakObservedOwnedProcessesIncludingTestDriver",
                   "peakObservedOwnedPythonProcessesIncludingTestDriver", "peakObservedOwnedJobConsoleHosts")
    saved = {name: REPORT[name] for name in report_keys}
    rejected = []
    try:
        REPORT["ownedProcessObservations"] = []
        def snapshot(table, alive=False, handle=1):
            process.alive, process.process = alive, handle
            process.owned_pids = lambda: set(table)
            with replace(runner, "processes", lambda: table):
                return owned_process_snapshot(process)
        inventory = snapshot({101: console})
        assert inventory["pythonPids"] == [] and inventory["consoleHostPids"] == [101], inventory
        assert inventory["exitedRootConsoleOwner"] == {"pid": process.pid, "exitCode": 0,
                                                       "verifiedByHandle": True}, inventory
        scenarios = (
            ("live-root", {101: console}, True, 1),
            ("missing-root-handle", {101: console}, False, None),
            ("wrong-parent", {101: {"name": "conhost.exe", "parent": 999}}, False, 1),
            ("unknown-descendant", {101: console, 102: {"name": "unexpected.exe", "parent": process.pid}}, False, 1),
            ("extra-python-descendant", {101: console, 102: {"name": Path(sys.executable).name,
                                                            "parent": process.pid}}, False, 1),
            ("extra-console-host", {101: console, 102: console}, False, 1),
        )
        for name, table, alive, handle in scenarios:
            try:
                snapshot(table, alive, handle)
            except AssertionError:
                rejected.append(name)
            else:
                raise AssertionError("Unsafe fast-exit process inventory was accepted: " + name)
        return {"verifiedExitedRootConsoleOwner": inventory["exitedRootConsoleOwner"], "rejected": rejected}
    finally:
        REPORT.update(saved)


def pure_guard_abort(mode):
    instances = []

    class SelectedProcess(FakeProcess):
        def __init__(self, *arguments):
            super().__init__(*arguments)
            self.alive, self.active = mode == "memory", 1
            instances.append(self)

        def active_processes(self):
            if mode == "probe":
                raise OSError("injected job accounting failure")
            return super().active_processes()

    samples = iter(({"physicalMiB": 1000, "commitMiB": 1000, "diskMiB": 1024},
                    {"physicalMiB": 383, "commitMiB": 1000, "diskMiB": 1024}))
    with replace(runner, "resource_snapshot", lambda unused: next(samples)), replace(runner, "processes", lambda: {}):
        with replace(runner, "WindowsJobProcess", SelectedProcess):
            result = runner.run_guarded([], WORK, {}, None)
    guard = result["resourceGuard"]
    assert guard["aborted"] and instances[0].closed, result
    expected = {"memory": "memory", "residual": "owned-descendants-remained", "probe": "owned-process-cleanup-unverified"}
    assert guard["reason"] == expected[mode], result
    assert guard["jobEmptyVerified"] is (mode != "probe"), result
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--logic-only", action="store_true", help="Run five pure logic cases; never create child processes")
    arguments = parser.parse_args()
    if os.name != "nt" or TEMPORARY.exists():
        raise RuntimeError("Requires Windows and a fresh owned temporary directory")
    TEMPORARY.mkdir()
    cases = [("prelaunch_denial_never_creates_process", pure_prelaunch_denial, False),
             ("accounting_probe_failure_never_verifies_cleanup", pure_cleanup_accounting_failure, False),
             ("running_384_mib_line_stops_owned_job", lambda: pure_guard_abort("memory"), False),
             ("remaining_descendant_aborts_batch", lambda: pure_guard_abort("residual"), False),
             ("job_probe_failure_aborts_batch", lambda: pure_guard_abort("probe"), False),
             ("native_normal_exit_and_zero_active_processes", native_normal_exit, True),
             ("native_cmd_wrapper_quotes_space_paths", native_cmd_quoting, True),
             ("native_orphaned_grandchild_is_owned_and_removed", native_orphaned_grandchild, True),
             ("native_kill_on_last_job_handle_close", native_kill_on_job_close, True),
             ("native_assignment_failure_never_runs_suspended_child", lambda: native_suspended_failure("AssignProcessToJobObject"), True),
             ("native_resume_failure_removes_assigned_child", lambda: native_suspended_failure("ResumeThread"), True)]
    assert tuple(name for name, action, native in cases) == runner.PROCESS_GUARD_CASES
    REPORT["logicOnly"] = arguments.logic_only
    try:
        for name, action, native in cases:
            record = {"name": name, "startedAt": runner.now(), "nativeChildProcesses": native}
            try:
                if native and arguments.logic_only:
                    raise NativeCasesBlocked("Explicit logic-only run after real resource admission was denied; native cases were not attempted")
                if native:
                    check_resources(launch=True)
                record.update(status="passed", detail=action())
            except NativeCasesBlocked as failure:
                record.update(status="not-run-logic-only", error=str(failure))
            except ResourcesUnavailable as failure:
                record.update(status="not-run-resource-guard", error=str(failure))
            except BaseException as failure:
                record.update(status="failed", error=type(failure).__name__ + ": " + str(failure))
            record["endedAt"] = runner.now()
            REPORT["cases"].append(record)
            print(json.dumps({"case": name, "status": record["status"], "error": record.get("error")}), flush=True)
        REPORT["runnerUnchanged"] = runner.sha(WORK / "run.py") == REPORT["driverSha256"]
        REPORT["testDriverUnchanged"] = runner.sha(Path(__file__)) == REPORT["testDriverSha256"]
        REPORT["passed"] = (all(case["status"] == "passed" for case in REPORT["cases"])
                            and REPORT["runnerUnchanged"] and REPORT["testDriverUnchanged"])
    finally:
        REPORT["endedAt"] = runner.now()
        runner.save(WORK / "test_run-result.json", REPORT)
        shutil.rmtree(TEMPORARY)
    print(json.dumps({"passed": REPORT["passed"], "cases": len(REPORT["cases"]),
                      "report": str(WORK / "test_run-result.json")}), flush=True)
    return 0 if REPORT["passed"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
