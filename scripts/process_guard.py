"""Run one trusted build command with fixed resource and ownership guards.

Windows children enter a kill-on-close Job Object before their suspended root
thread resumes. Linux uses a new session/process group, not an arbitrary process
tree: trusted commands and descendants must not call setsid/setpgid to escape.
Linux parent death is not a kill-on-close guarantee. Other platforms are refused.
Java accounting recognizes the ordinary java/javaw executable process names;
renamed executables and hostile children are outside this cooperative boundary.
Linux availableMemoryBudgetMiB is available memory plus remaining swap, bounded
by visible cgroup v2 memory/swap headroom, not the kernel CommitLimit. Hidden
cgroup ancestors cannot be inventoried. The Java budget is sampled accounting,
not a hard process limit or a reservation of the observed resources. The lock
serializes cooperative guard callers only. The thresholds have no override.
"""
from __future__ import annotations

from contextlib import contextmanager
import ctypes
from ctypes import wintypes
from datetime import datetime, timezone
import hashlib
import json
import math
import os
from pathlib import Path, PurePosixPath
import re
import shutil
import signal
import stat
import subprocess
import sys
import tempfile
import threading
import time


_MIB = 1024 * 1024
_ADMISSION_SECONDS = 15
_ADMISSION_INTERVAL = 5
_ADMISSION_SAMPLES = 3
_ADMISSION_MEMORY_MIB = 1400
_ADMISSION_DISK_MIB = 2048
_RUN_MEMORY_MIB = 384
_RUN_DISK_MIB = 256
_RUN_INTERVAL = 0.5
_CLEANUP_SECONDS = 30
_THREAD_LOCK = threading.Lock()


class GuardError(RuntimeError):
    def __init__(self, message, report=None):
        super().__init__(message)
        self.report = report


class _Refused(RuntimeError):
    def __init__(self, reason):
        super().__init__(reason)
        self.reason = reason


def _now():
    return datetime.now(timezone.utc).isoformat()


def _error(failure):
    return type(failure).__name__ + ": " + str(failure)[:512]


def _platform():
    if sys.platform == "win32":
        return "windows"
    if sys.platform.startswith("linux"):
        return "linux"
    raise OSError("Unsupported process/resource accounting platform")


def _lock_path():
    identity = str(Path.home().resolve()).encode("utf-8")
    return Path(tempfile.gettempdir()) / ("stargenesis-process-guard-" + hashlib.sha256(identity).hexdigest() + ".lock")


@contextmanager
def _serial_lock():
    if not _THREAD_LOCK.acquire(blocking=False):
        raise _Refused("serial-lock-unavailable")
    stream = None
    descriptor = None
    locked = False
    kind = None
    try:
        kind = _platform()
        flags = os.O_CREAT | os.O_RDWR | getattr(os, "O_NOFOLLOW", 0)
        descriptor = os.open(_lock_path(), flags, 0o600)
        stream = os.fdopen(descriptor, "r+b", buffering=0)
        descriptor = None
        metadata = os.fstat(stream.fileno())
        if not stat.S_ISREG(metadata.st_mode) or kind == "linux" and metadata.st_uid != os.getuid():
            raise OSError("The per-user guard lock is not an owned regular file")
        if metadata.st_size == 0:
            stream.write(b"0")
        stream.seek(0)
        try:
            if kind == "windows":
                import msvcrt
                msvcrt.locking(stream.fileno(), msvcrt.LK_NBLCK, 1)
            else:
                import fcntl
                fcntl.flock(stream.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
        except OSError as failure:
            raise _Refused("serial-lock-unavailable") from failure
        locked = True
        yield
    finally:
        try:
            if descriptor is not None:
                os.close(descriptor)
            if stream is not None:
                try:
                    if locked:
                        stream.seek(0)
                        if kind == "windows":
                            import msvcrt
                            msvcrt.locking(stream.fileno(), msvcrt.LK_UNLCK, 1)
                        else:
                            import fcntl
                            fcntl.flock(stream.fileno(), fcntl.LOCK_UN)
                finally:
                    stream.close()
        finally:
            _THREAD_LOCK.release()


class _MemoryStatus(ctypes.Structure):
    _fields_ = [("length", wintypes.DWORD), ("load", wintypes.DWORD),
                *[(name, ctypes.c_ulonglong) for name in
                  ("totalPhysical", "availablePhysical", "totalPageFile", "availablePageFile",
                   "totalVirtual", "availableVirtual", "extendedVirtual")]]


def _windows_memory():
    kernel = ctypes.WinDLL("kernel32", use_last_error=True)
    kernel.GlobalMemoryStatusEx.argtypes = [ctypes.POINTER(_MemoryStatus)]
    kernel.GlobalMemoryStatusEx.restype = wintypes.BOOL
    value = _MemoryStatus()
    value.length = ctypes.sizeof(value)
    if not kernel.GlobalMemoryStatusEx(ctypes.byref(value)):
        raise ctypes.WinError(ctypes.get_last_error())
    return {"physicalMiB": value.availablePhysical // _MIB,
            "availableMemoryBudgetMiB": value.availablePageFile // _MIB,
            "commitMiB": value.availablePageFile // _MIB, "memoryAccounting": "windows-available-commit"}


def _read_text(path):
    value = Path(path).read_text(encoding="utf-8")
    if len(value) > 1024 * 1024:
        raise OSError("Oversized resource accounting input")
    return value


def _unescape_mount(value):
    return re.sub(r"\\([0-7]{3})", lambda match: chr(int(match.group(1), 8)), value)


def _absolute_cgroup_path(value):
    path = PurePosixPath(value)
    if not path.is_absolute() or ".." in path.parts:
        raise OSError("Invalid cgroup path")
    return path


def _cgroup_directory(membership, mounts):
    groups = [line[3:] for line in membership.splitlines() if line.startswith("0::")]
    if len(groups) != 1:
        raise OSError("A unique cgroup v2 membership is required")
    group = _absolute_cgroup_path(groups[0])
    candidates = []
    for line in mounts.splitlines():
        before, separator, after = line.partition(" - ")
        if not separator or after.split()[:1] != ["cgroup2"]:
            continue
        fields = before.split()
        if len(fields) < 6:
            raise OSError("Invalid cgroup v2 mount record")
        root = _absolute_cgroup_path(_unescape_mount(fields[3]))
        mount = _absolute_cgroup_path(_unescape_mount(fields[4]))
        try:
            relative = group.relative_to(root)
        except ValueError:
            continue
        candidates.append((len(root.parts), Path(str(mount)), Path(str(mount / relative)), root == PurePosixPath("/")))
    if not candidates:
        raise OSError("The cgroup v2 membership has no visible mount")
    candidates.sort(key=lambda candidate: candidate[0])
    _, mount, directory, hierarchy_root_visible = candidates[0]
    return mount, directory, hierarchy_root_visible


def _nonnegative_integer(value):
    value = value.strip()
    if not re.fullmatch(r"[0-9]+", value):
        raise OSError("Invalid resource accounting number")
    return int(value)


def _cgroup_headroom(directory, prefix):
    maximum = _read_text(directory / (prefix + ".max")).strip()
    current = _nonnegative_integer(_read_text(directory / (prefix + ".current")))
    if maximum == "max":
        return None
    return max(0, _nonnegative_integer(maximum) - current)


def _cgroup_root_without_memory_files(directory):
    absent = 0
    for name in ("memory.max", "memory.current", "memory.swap.max", "memory.swap.current"):
        try:
            _read_text(directory / name)
        except FileNotFoundError:
            absent += 1
    if absent == 0:
        return False
    if absent != 4 or "memory" not in _read_text(directory / "cgroup.controllers").split():
        raise OSError("Incomplete cgroup root memory accounting")
    return True


def _linux_memory():
    membership = _read_text("/proc/self/cgroup")
    mounts = _read_text("/proc/self/mountinfo")
    values = {}
    for line in _read_text("/proc/meminfo").splitlines():
        match = re.fullmatch(r"([A-Za-z_()]+):\s+([0-9]+) kB", line)
        if match:
            values[match.group(1)] = int(match.group(2)) * 1024
    if any(name not in values for name in ("MemTotal", "MemAvailable", "SwapTotal", "SwapFree")):
        raise OSError("Required Linux memory accounting is unavailable")
    if values["MemAvailable"] > values["MemTotal"] or values["SwapFree"] > values["SwapTotal"]:
        raise OSError("Inconsistent Linux memory accounting")
    mount, directory, hierarchy_root_visible = _cgroup_directory(membership, mounts)
    physical, swap = values["MemAvailable"], values["SwapFree"]
    ancestors = 0
    while True:
        unbounded_root = (directory == mount and hierarchy_root_visible
                          and _cgroup_root_without_memory_files(directory))
        memory_headroom = None if unbounded_root else _cgroup_headroom(directory, "memory")
        swap_headroom = None if unbounded_root else _cgroup_headroom(directory, "memory.swap")
        if memory_headroom is not None:
            physical = min(physical, memory_headroom)
        if swap_headroom is not None:
            swap = min(swap, swap_headroom)
        ancestors += 1
        if directory == mount:
            break
        if ancestors >= 128 or directory.parent == directory:
            raise OSError("Cannot bound the cgroup ancestor hierarchy")
        directory = directory.parent
    if _read_text("/proc/self/cgroup") != membership or _read_text("/proc/self/mountinfo") != mounts:
        raise OSError("The cgroup accounting context changed during the probe")
    return {"physicalMiB": physical // _MIB, "availableMemoryBudgetMiB": (physical + swap) // _MIB,
            "memoryAccounting": "linux-memavailable-plus-swap-cgroup-v2", "cgroupAncestors": ancestors}


def _resource_snapshot(directory):
    result = _windows_memory() if _platform() == "windows" else _linux_memory()
    result["diskMiB"] = shutil.disk_usage(directory).free // _MIB
    for key in ("physicalMiB", "availableMemoryBudgetMiB", "diskMiB"):
        if type(result.get(key)) is not int or result[key] < 0:
            raise OSError("Unknown or invalid resource availability")
    return result


class _ProcessEntry(ctypes.Structure):
    _fields_ = [("dwSize", wintypes.DWORD), ("cntUsage", wintypes.DWORD), ("th32ProcessID", wintypes.DWORD),
                ("th32DefaultHeapID", ctypes.c_size_t), ("th32ModuleID", wintypes.DWORD), ("cntThreads", wintypes.DWORD),
                ("th32ParentProcessID", wintypes.DWORD), ("pcPriClassBase", wintypes.LONG), ("dwFlags", wintypes.DWORD),
                ("szExeFile", wintypes.WCHAR * 260)]


def _windows_process_table():
    kernel = ctypes.WinDLL("kernel32", use_last_error=True)
    kernel.CreateToolhelp32Snapshot.argtypes = [wintypes.DWORD, wintypes.DWORD]
    kernel.CreateToolhelp32Snapshot.restype = wintypes.HANDLE
    for name in ("Process32FirstW", "Process32NextW"):
        method = getattr(kernel, name)
        method.argtypes = [wintypes.HANDLE, ctypes.POINTER(_ProcessEntry)]
        method.restype = wintypes.BOOL
    kernel.CloseHandle.argtypes = [wintypes.HANDLE]
    kernel.CloseHandle.restype = wintypes.BOOL
    handle = kernel.CreateToolhelp32Snapshot(2, 0)
    if handle == ctypes.c_void_p(-1).value:
        raise ctypes.WinError(ctypes.get_last_error())
    try:
        entry, result = _ProcessEntry(), {}
        entry.dwSize = ctypes.sizeof(entry)
        if not kernel.Process32FirstW(handle, ctypes.byref(entry)):
            raise ctypes.WinError(ctypes.get_last_error())
        while True:
            result[entry.th32ProcessID] = {"parent": entry.th32ParentProcessID, "name": entry.szExeFile.lower()}
            if not kernel.Process32NextW(handle, ctypes.byref(entry)):
                if ctypes.get_last_error() != 18:
                    raise ctypes.WinError(ctypes.get_last_error())
                return result
    finally:
        if not kernel.CloseHandle(handle):
            raise ctypes.WinError(ctypes.get_last_error())


def _parse_proc_stat(value, expected_pid):
    match = re.fullmatch(r"([0-9]+) \((.*)\) (.+)\n?", value, re.DOTALL)
    if not match or int(match.group(1)) != expected_pid:
        raise OSError("Invalid Linux process identity")
    fields = match.group(3).split()
    if len(fields) < 20:
        raise OSError("Incomplete Linux process accounting")
    return {"name": match.group(2).lower(), "state": fields[0], "parent": _nonnegative_integer(fields[1]),
            "group": _nonnegative_integer(fields[2]), "session": _nonnegative_integer(fields[3]),
            "startTime": _nonnegative_integer(fields[19])}


def _linux_process_table():
    result = {}
    for directory in Path("/proc").iterdir():
        if not directory.name.isdecimal():
            continue
        try:
            result[int(directory.name)] = _parse_proc_stat(_read_text(directory / "stat"), int(directory.name))
        except (FileNotFoundError, ProcessLookupError):
            continue
        if len(result) > 262144:
            raise OSError("Process inventory exceeds its accounting bound")
    return result


def _process_table():
    return _windows_process_table() if _platform() == "windows" else _linux_process_table()


def _java_pids(table):
    return {pid for pid, entry in table.items() if entry["name"] in ("java", "javaw", "java.exe", "javaw.exe")}


class _JobBasicLimits(ctypes.Structure):
    _fields_ = [("processTime", ctypes.c_longlong), ("jobTime", ctypes.c_longlong),
                ("flags", wintypes.DWORD), ("minimumWorkingSet", ctypes.c_size_t),
                ("maximumWorkingSet", ctypes.c_size_t), ("activeProcessLimit", wintypes.DWORD),
                ("affinity", ctypes.c_size_t), ("priority", wintypes.DWORD), ("scheduling", wintypes.DWORD)]


class _JobIoCounters(ctypes.Structure):
    _fields_ = [(name, ctypes.c_ulonglong) for name in
                ("readOperations", "writeOperations", "otherOperations", "readBytes", "writeBytes", "otherBytes")]


class _JobExtendedLimits(ctypes.Structure):
    _fields_ = [("basic", _JobBasicLimits), ("io", _JobIoCounters),
                *[(name, ctypes.c_size_t) for name in ("processMemory", "jobMemory", "peakProcessMemory", "peakJobMemory")]]


class _JobAccounting(ctypes.Structure):
    _fields_ = [(name, ctypes.c_longlong) for name in ("userTime", "kernelTime", "periodUserTime", "periodKernelTime")] + [
        (name, wintypes.DWORD) for name in ("pageFaults", "totalProcesses", "activeProcesses", "terminatedProcesses")]


def _windows_support():
    import _winapi
    import msvcrt
    kernel = ctypes.WinDLL("kernel32", use_last_error=True)
    signatures = {
        "CreateJobObjectW": ([ctypes.c_void_p, wintypes.LPCWSTR], wintypes.HANDLE),
        "SetInformationJobObject": ([wintypes.HANDLE, ctypes.c_int, ctypes.c_void_p, wintypes.DWORD], wintypes.BOOL),
        "AssignProcessToJobObject": ([wintypes.HANDLE, wintypes.HANDLE], wintypes.BOOL),
        "QueryInformationJobObject": ([wintypes.HANDLE, ctypes.c_int, ctypes.c_void_p, wintypes.DWORD,
                                       ctypes.POINTER(wintypes.DWORD)], wintypes.BOOL),
        "TerminateJobObject": ([wintypes.HANDLE, wintypes.UINT], wintypes.BOOL),
        "ResumeThread": ([wintypes.HANDLE], wintypes.DWORD),
    }
    for name, (arguments, result) in signatures.items():
        method = getattr(kernel, name)
        method.argtypes, method.restype = arguments, result
    return _winapi, kernel, msvcrt.get_osfhandle


class _WindowsJobProcess:
    ownership = "windows-job-object"

    def __init__(self):
        self.native, self.kernel, self.os_handle = _windows_support()
        self.job = self.process = self.pid = None
        self.assigned = self.kill_on_close = self.resumed = False

    def start(self, command, cwd, environment, log):
        self.job = self.kernel.CreateJobObjectW(None, None)
        if not self.job:
            raise ctypes.WinError(ctypes.get_last_error())
        inherited, thread = [], None
        try:
            limits = _JobExtendedLimits()
            limits.basic.flags = 0x2000
            if not self.kernel.SetInformationJobObject(self.job, 9, ctypes.byref(limits), ctypes.sizeof(limits)):
                raise ctypes.WinError(ctypes.get_last_error())
            self.kill_on_close = True
            startup = subprocess.STARTUPINFO()
            startup.dwFlags = 0x00000100
            current = self.native.GetCurrentProcess()
            with open(os.devnull, "rb") as null:
                for handle in (self.os_handle(null.fileno()), self.os_handle(log.fileno())):
                    inherited.append(self.native.DuplicateHandle(current, handle, current, 0, True,
                                                                 self.native.DUPLICATE_SAME_ACCESS))
                startup.hStdInput, startup.hStdOutput, startup.hStdError = inherited[0], inherited[1], inherited[1]
                startup.lpAttributeList = {"handle_list": inherited}
                application, command_line = str(command[0]), subprocess.list2cmdline(command)
                if Path(application).suffix.lower() in (".cmd", ".bat"):
                    if any(re.search(r'[&|<>^()%!\r\n]', argument) for argument in command):
                        raise OSError("Command-interpreter metacharacters are not supported in batch arguments")
                    application = str(Path(os.environ["SystemRoot"]) / "System32/cmd.exe")
                    command_line = subprocess.list2cmdline([application]) + ' /d /s /c "' + command_line + '"'
                self.process, thread, self.pid, _ = self.native.CreateProcess(
                    application, command_line, None, None, True, 0x00000004 | 0x08000000,
                    environment, str(cwd), startup)
            if not self.kernel.AssignProcessToJobObject(self.job, self.process):
                raise ctypes.WinError(ctypes.get_last_error())
            self.assigned = True
            if self.kernel.ResumeThread(thread) != 1:
                raise OSError("The suspended root thread did not resume exactly once")
            self.resumed = True
        finally:
            try:
                if thread is not None:
                    self.native.CloseHandle(thread)
            finally:
                for handle in inherited:
                    self.native.CloseHandle(handle)

    def poll(self):
        if self.process is None:
            return None
        status = self.native.WaitForSingleObject(self.process, 0)
        if status == self.native.WAIT_TIMEOUT:
            return None
        if status != self.native.WAIT_OBJECT_0:
            raise OSError("Unexpected root process wait result: " + str(status))
        return self.native.GetExitCodeProcess(self.process)

    def wait(self, timeout):
        status = self.native.WaitForSingleObject(self.process, int(timeout * 1000))
        if status == self.native.WAIT_TIMEOUT:
            raise subprocess.TimeoutExpired(str(self.pid), timeout)
        if status != self.native.WAIT_OBJECT_0:
            raise OSError("Unexpected root process wait result: " + str(status))
        return self.native.GetExitCodeProcess(self.process)

    def active_processes(self):
        if not self.assigned and self.process is not None:
            return int(self.poll() is None)
        if self.job is None:
            if self.pid is not None:
                raise OSError("The owned job handle is unavailable")
            return 0
        accounting = _JobAccounting()
        if not self.kernel.QueryInformationJobObject(self.job, 1, ctypes.byref(accounting), ctypes.sizeof(accounting), None):
            raise ctypes.WinError(ctypes.get_last_error())
        return accounting.activeProcesses

    def owned_pids(self):
        if not self.assigned:
            return {self.pid} if self.process is not None and self.poll() is None else set()
        capacity = 16
        for _ in range(8):
            class JobPids(ctypes.Structure):
                _fields_ = [("assigned", wintypes.DWORD), ("listed", wintypes.DWORD), ("pids", ctypes.c_size_t * capacity)]

            result = JobPids()
            success = self.kernel.QueryInformationJobObject(self.job, 3, ctypes.byref(result), ctypes.sizeof(result), None)
            if success and result.listed == result.assigned and result.listed <= capacity:
                return set(result.pids[:result.listed])
            if not success and ctypes.get_last_error() != 234:
                raise ctypes.WinError(ctypes.get_last_error())
            capacity = max(capacity * 2, result.assigned)
            if capacity > 4096:
                break
        raise OSError("Cannot obtain a complete bounded job process inventory")

    def terminate(self):
        if not self.assigned and self.process is not None:
            self.native.TerminateProcess(self.process, 1)
        elif self.job is not None and not self.kernel.TerminateJobObject(self.job, 1):
            raise ctypes.WinError(ctypes.get_last_error())

    def release_root(self):
        if self.process is not None:
            self.native.CloseHandle(self.process)
            self.process = None

    def close(self):
        try:
            if self.job is not None:
                self.native.CloseHandle(self.job)
                self.job = None
        finally:
            self.release_root()


class _PosixGroupProcess:
    ownership = "linux-process-group-trusted-descendants"

    def __init__(self):
        self.process = self.pid = self.start_time = None

    def start(self, command, cwd, environment, log):
        if _platform() != "linux":
            raise OSError("Linux /proc accounting is required for process groups")
        self.process = subprocess.Popen(command, cwd=str(cwd), env=environment, stdin=subprocess.DEVNULL,
                                        stdout=log, stderr=subprocess.STDOUT, close_fds=True, start_new_session=True)
        self.pid = self.process.pid
        if self.pid <= 1 or self.pid == os.getpgrp():
            raise OSError("Refusing an unsafe owned process-group identity")
        table = _linux_process_table()
        root = table.get(self.pid)
        if root is None or root["group"] != self.pid or root["session"] != self.pid:
            raise OSError("The new process session cannot be verified")
        self.start_time = root["startTime"]

    def poll(self):
        return None if self.process is None else self.process.poll()

    def wait(self, timeout):
        return self.process.wait(timeout=timeout)

    def owned_pids(self):
        if self.pid is None:
            return set()
        if self.pid <= 1 or self.pid == os.getpgrp():
            raise OSError("Unsafe owned process-group identity")
        table = _linux_process_table()
        root = table.get(self.pid)
        if root is not None and self.start_time is not None and root["startTime"] != self.start_time:
            raise OSError("The process-group root PID has been reused")
        if self.start_time is None and (root is not None or any(entry["group"] == self.pid for entry in table.values())):
            raise OSError("The owned process-group start identity was not verified")
        owned = set()
        for pid, entry in table.items():
            if entry["group"] == self.pid:
                if entry["session"] != self.pid:
                    raise OSError("The owned process-group session changed")
                owned.add(pid)
        return owned

    def active_processes(self):
        return len(self.owned_pids())

    def terminate(self):
        if self.owned_pids():
            try:
                os.killpg(self.pid, signal.SIGKILL)
            except ProcessLookupError:
                pass

    def release_root(self):
        self.process = None

    def close(self):
        self.release_root()


def _new_process():
    return _WindowsJobProcess() if _platform() == "windows" else _PosixGroupProcess()


def _stop_owned(process):
    cleanup = {"activeProcessesBeforeCleanup": None, "activeProcesses": None, "emptyVerified": False,
               "terminationRequested": False, "closed": False, "errors": [], "exitCode": None}
    try:
        try:
            cleanup["exitCode"] = process.poll()
            if cleanup["exitCode"] is not None:
                process.release_root()
        except Exception as failure:
            cleanup["errors"].append("root-poll: " + _error(failure))
        try:
            cleanup["activeProcessesBeforeCleanup"] = process.active_processes()
        except Exception as failure:
            cleanup["errors"].append("initial-accounting: " + _error(failure))
        if cleanup["activeProcessesBeforeCleanup"] != 0:
            cleanup["terminationRequested"] = True
            try:
                process.terminate()
            except Exception as failure:
                cleanup["errors"].append("terminate-owned: " + _error(failure))
        if process.process is not None:
            try:
                cleanup["exitCode"] = process.wait(_CLEANUP_SECONDS)
                process.release_root()
            except Exception as failure:
                cleanup["errors"].append("root-wait: " + _error(failure))
        deadline = time.monotonic() + _CLEANUP_SECONDS
        while True:
            try:
                cleanup["activeProcesses"] = process.active_processes()
            except Exception as failure:
                cleanup["errors"].append("final-accounting: " + _error(failure))
                break
            if cleanup["activeProcesses"] == 0 or time.monotonic() >= deadline:
                break
            time.sleep(0.05)
    finally:
        try:
            process.close()
            cleanup["closed"] = True
        except Exception as failure:
            cleanup["errors"].append("close-owned: " + _error(failure))
    cleanup["emptyVerified"] = cleanup["activeProcesses"] == 0 and cleanup["closed"] and not cleanup["errors"]
    return cleanup


def _admit(cwd, report):
    deadline, stable = time.monotonic() + _ADMISSION_SECONDS, 0
    while True:
        sample = {"at": _now(), "ready": False, "stableSamples": 0}
        try:
            sample.update(_resource_snapshot(cwd))
            sample["otherJavaProcesses"] = sorted(_java_pids(_process_table()))
        except Exception as failure:
            sample["probeError"] = _error(failure)
            report["admission"]["samples"].append(sample)
            raise _Refused("admission-probe-unavailable") from failure
        eligible = (not sample["otherJavaProcesses"] and sample["physicalMiB"] >= _ADMISSION_MEMORY_MIB
                    and sample["availableMemoryBudgetMiB"] >= _ADMISSION_MEMORY_MIB
                    and sample["diskMiB"] >= _ADMISSION_DISK_MIB)
        stable = stable + 1 if eligible else 0
        sample.update(stableSamples=stable, ready=stable >= _ADMISSION_SAMPLES)
        report["admission"]["samples"].append(sample)
        if sample["ready"]:
            report["admission"]["admitted"] = True
            return
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise _Refused("admission-resource-blocked")
        time.sleep(min(_ADMISSION_INTERVAL, remaining))


def _prelaunch(cwd, report):
    sample = _resource_snapshot(cwd)
    sample["otherJavaProcesses"] = sorted(_java_pids(_process_table()))
    report["prelaunch"] = sample
    if (sample["otherJavaProcesses"] or sample["physicalMiB"] < _ADMISSION_MEMORY_MIB
            or sample["availableMemoryBudgetMiB"] < _ADMISSION_MEMORY_MIB or sample["diskMiB"] < _ADMISSION_DISK_MIB):
        raise _Refused("prelaunch-admission-changed")


def _monitor(process, cwd, report, max_java_processes, timeout):
    started = time.monotonic()
    runtime = report["runtime"]
    while True:
        exit_code = process.poll()
        sample = _resource_snapshot(cwd)
        table, owned = _process_table(), process.owned_pids()
        javas = _java_pids(table)
        runtime["samples"] += 1
        runtime["lastSample"] = sample
        runtime["peakOwnedJavaProcesses"] = max(runtime["peakOwnedJavaProcesses"], len(javas & owned))
        for key in ("physicalMiB", "availableMemoryBudgetMiB", "diskMiB"):
            previous = runtime["minimumObserved"].get(key)
            runtime["minimumObserved"][key] = sample[key] if previous is None else min(previous, sample[key])
        if min(sample["physicalMiB"], sample["availableMemoryBudgetMiB"]) < _RUN_MEMORY_MIB:
            raise _Refused("runtime-memory")
        if sample["diskMiB"] < _RUN_DISK_MIB:
            raise _Refused("runtime-disk")
        if javas - owned:
            runtime["otherJavaProcesses"] = sorted(javas - owned)
            raise _Refused("runtime-other-java")
        if len(javas & owned) > max_java_processes:
            runtime["ownedJavaProcesses"] = sorted(javas & owned)
            raise _Refused("runtime-java-budget")
        if time.monotonic() - started >= timeout:
            raise _Refused("runtime-timeout")
        if exit_code is not None:
            return exit_code
        time.sleep(_RUN_INTERVAL)


def _persist(log_path, report):
    path = Path(str(log_path) + ".guard.json")
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def run_checked(command, cwd, env, log_path, *, max_java_processes=1, timeout=3600):
    """Return the JSON report only for exit zero and fully verified owned cleanup.

    Every failure raises GuardError with its JSON-compatible ``report`` and writes
    ``str(log_path) + '.guard.json'`` when that destination is writable. A failed
    receipt write is itself a failure. The global per-user OS lock is never
    unlinked, so independent callers cannot create separate lock-file inodes.
    """
    report = {"startedAt": _now(), "endedAt": None, "passed": False, "status": "not-started", "reason": None,
              "exitCode": None, "admission": {"admitted": False, "samples": [], "maximumSeconds": _ADMISSION_SECONDS,
                  "requiredStableSamples": _ADMISSION_SAMPLES, "sampleIntervalSeconds": _ADMISSION_INTERVAL,
                  "minimumPhysicalMiB": _ADMISSION_MEMORY_MIB, "minimumAvailableMemoryBudgetMiB": _ADMISSION_MEMORY_MIB,
                  "minimumDiskMiB": _ADMISSION_DISK_MIB, "maximumExistingJavaProcesses": 0},
              "runtime": {"samples": 0, "minimumObserved": {}, "peakOwnedJavaProcesses": 0,
                  "minimumPhysicalMiB": _RUN_MEMORY_MIB, "minimumAvailableMemoryBudgetMiB": _RUN_MEMORY_MIB,
                  "minimumDiskMiB": _RUN_DISK_MIB, "sampleIntervalSeconds": _RUN_INTERVAL},
              "process": {"started": False, "pid": None, "ownership": None},
              "cleanup": {"required": False, "emptyVerified": False}, "errors": []}
    failure = None
    try:
        _persist(log_path, report)
        if type(max_java_processes) is not int or not 1 <= max_java_processes <= 8:
            raise _Refused("invalid-java-budget")
        if isinstance(timeout, bool) or not isinstance(timeout, (int, float)) or not math.isfinite(timeout) or timeout <= 0:
            raise _Refused("invalid-timeout")
        if not isinstance(command, (tuple, list)) or not command:
            raise _Refused("invalid-command")
        command = [os.fspath(argument) for argument in command]
        if any(not isinstance(argument, str) or not argument or "\0" in argument for argument in command):
            raise _Refused("invalid-command")
        if env is not None and (not isinstance(env, dict) or any(not isinstance(key, str) or not isinstance(value, str)
                or not key or "=" in key or "\0" in key or "\0" in value for key, value in env.items())):
            raise _Refused("invalid-environment")
        cwd = Path(cwd).resolve(strict=True)
        if not cwd.is_dir():
            raise _Refused("invalid-working-directory")
        report["runtime"].update(maximumJavaProcesses=max_java_processes, maximumSeconds=timeout)
        report["command"] = {"executableName": Path(command[0]).name, "argumentCount": len(command) - 1}
        with _serial_lock():
            report["platform"] = _platform()
            report["status"] = "admitting"
            _admit(cwd, report)
            _prelaunch(cwd, report)
            process = _new_process()
            report["process"]["ownership"] = process.ownership
            report["cleanup"] = {"required": True, "emptyVerified": False}
            try:
                Path(log_path).parent.mkdir(parents=True, exist_ok=True)
                with Path(log_path).open("wb") as log:
                    process.start(command, cwd, env, log)
                    report["process"].update(started=True, pid=process.pid)
                    if isinstance(process, _WindowsJobProcess):
                        report["process"].update(assignedBeforeResume=process.assigned, resumed=process.resumed,
                                                killOnJobClose=process.kill_on_close, breakawayAllowed=False)
                    else:
                        report["process"].update(scope="process-group", trustedDescendantsMustNotEscapeSession=True)
                    report["status"] = "running"
                    _persist(log_path, report)
                    report["exitCode"] = _monitor(process, cwd, report, max_java_processes, timeout)
            finally:
                report["process"]["pid"] = process.pid
                report["cleanup"] = dict(_stop_owned(process), required=True)
            cleanup = report["cleanup"]
            if not cleanup["emptyVerified"]:
                raise _Refused("owned-cleanup-unverified")
            if cleanup["activeProcessesBeforeCleanup"] != 0:
                raise _Refused("owned-descendants-remained")
            if report["exitCode"] != 0:
                raise _Refused("nonzero-exit")
            report.update(passed=True, status="passed")
    except BaseException as caught:
        failure = caught
        report.update(passed=False, status="failed", reason=caught.reason if isinstance(caught, _Refused)
                      else "guard-probe-or-operation-failed")
        report["errors"].append(_error(caught))
    finally:
        report["endedAt"] = _now()
        try:
            _persist(log_path, report)
        except BaseException as caught:
            failure = caught
            report.update(passed=False, status="failed", reason="guard-report-write-failed")
            report["errors"].append(_error(caught))
    if not report["passed"]:
        raise GuardError("Process guard refused or failed: " + str(report["reason"]), report) from failure
    return report
