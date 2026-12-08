"""Exercise only Windows ownership/cleanup using bounded -S -B Python children."""
from __future__ import annotations

import argparse
from contextlib import contextmanager
import ctypes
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
          "minimumObservedPhysicalMiB": None, "minimumObservedCommitMiB": None,
          "driverSha256": runner.sha(WORK / "run.py"), "testDriverSha256": runner.sha(Path(__file__)), "cases": []}


class ResourcesUnavailable(RuntimeError):
    pass


class NativeCasesBlocked(RuntimeError):
    pass


def check_resources(launch=False, process=None):
    sample = NATIVE_RESOURCES(WORK)
    for name, key in (("minimumObservedPhysicalMiB", "physicalMiB"), ("minimumObservedCommitMiB", "commitMiB")):
        REPORT[name] = sample[key] if REPORT[name] is None else min(REPORT[name], sample[key])
    physical = REPORT["minimumLaunchPhysicalMiB" if launch else "minimumRunningPhysicalMiB"]
    commit = REPORT["minimumLaunchCommitMiB" if launch else "minimumRunningCommitMiB"]
    if sample["physicalMiB"] < physical or sample["commitMiB"] < commit or sample["diskMiB"] < 256:
        raise ResourcesUnavailable(json.dumps(sample))
    if process is not None and process.job is not None:
        owned = process.owned_pids()
        assert os.getpid() not in owned, "The test driver must remain outside its child's job"
        assert len(owned) <= 2, "Test spawned more than two owned descendants"
        REPORT["peakObservedOwnedProcessesIncludingTestDriver"] = max(
            REPORT["peakObservedOwnedProcessesIncludingTestDriver"], len(owned) + 1)
    return sample


def wait_for(predicate, process, timeout=4):
    deadline = time.monotonic() + timeout
    while True:
        check_resources(process=process)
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
        wait_for(lambda: process.poll() is not None, process)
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
            wait_for(lambda: process.poll() is not None, process)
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
            "subprocess.Popen([sys.executable,'-S','-B','-c'," + repr(grandchild) + "]);"
            "marker=Path(" + repr(str(marker)) + ");deadline=time.monotonic()+3\n"
            "while not marker.exists() and time.monotonic()<deadline: time.sleep(0.025)\n"
            "raise SystemExit(0 if marker.exists() else 9)")
    with launch(code, "orphan") as process:
        wait_for(lambda: marker.exists() and process.poll() is not None, process)
        grandchild_pid = int(marker.read_text(encoding="ascii"))
        assert grandchild_pid in process.owned_pids(), "Grandchild was not inherited into the job"
        cleanup = runner.stop_owned(process)
    assert cleanup["exitCode"] == 0 and cleanup["jobEmptyVerified"], cleanup
    assert cleanup["jobActiveProcessesBeforeCleanup"] == 1 and cleanup["jobTerminationRequested"], cleanup
    assert grandchild_pid not in runner.processes(), "Job-owned grandchild remained after verified cleanup"
    return dict(cleanup, grandchildPid=grandchild_pid, outsideTestDriverSurvived=True)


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
    return cleanup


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
