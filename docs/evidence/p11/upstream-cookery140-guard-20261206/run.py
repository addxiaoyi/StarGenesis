"""Prepare current inputs, or explicitly run one isolated memory-bounded Maven batch."""
from __future__ import annotations

import argparse
from collections import Counter
from contextlib import contextmanager
import ctypes
from ctypes import wintypes
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import time
import uuid
import xml.etree.ElementTree as ET


ROOT = Path(__file__).resolve().parents[2]
WORK = Path(__file__).resolve().parent
PROFILES = ("helstera-bridge", "craftengine-bridge", "cookery-bridge")
MODULES = ("stargenesis-api", "stargenesis-design", "stargenesis-sim", "stargenesis-integrations",
           "stargenesis-paper", "stargenesis-helstera", "stargenesis-craftengine", "stargenesis-cookery")
BRIDGES = ("cookery", "farmersdelight", "instrument", "textfx")
CORE_TESTS = {
    "stargenesis-integrations": ("dev.stargenesis.integrations.CapabilityRegistryTest",
                                 "dev.stargenesis.integrations.CulinaryCatalogTest"),
    "stargenesis-paper": tuple("dev.stargenesis.paper." + name for name in (
        "GenesisCommandsTest", "GenesisShutdownTest", "PluginDescriptorTest",
        "StarGenesisPluginLifecycleTest", "GenesisConfigurationTest", "integration.CulinaryCatalogServiceTest",
        "integration.CulinaryCatalogControllerTest")),
    "stargenesis-cookery": ("dev.stargenesis.cookery.CookeryBridgePluginLifecycleTest",),
    "stargenesis-craftengine": ("dev.stargenesis.craftengine.CraftEngineBridgePluginLifecycleTest",),
    "stargenesis-helstera": ("dev.stargenesis.helstera.HelsteraCatalogPluginLifecycleTest",),
}
SCRIPT_INPUTS = (
    "build_release_candidate.py", "process_guard.py", "prepare_helstera_api.py", "helstera-api-lock.json",
    "patches/helstera-owned-visuals.patch", "patches/HELSTERA-LICENSE.txt",
    "prepare_craftengine_api.py", "craftengine-api-lock.json", "prepare_cookery_api.py",
    "cookery-api-lock.json", "cookery-api.init.gradle",
)
DIAGNOSTIC = re.compile(r"(?:hs_err_pid[0-9]+\.(?:log|mdmp)|replay_pid[0-9]+\.log|java_pid[0-9]+\.hprof)")
JAVA_TOKEN = re.compile(r'"""[\s\S]*?"""|"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'|//[^\n]*|/\*[\s\S]*?\*/')
TEST_METHOD = re.compile(r"@Test\b\s+(?:(?:public|protected|final|synchronized)\s+)*void\s+([A-Za-z_$][\w$]*)\s*\(\s*\)")
UNSUPPORTED_TEST = re.compile(r"@(ParameterizedTest|RepeatedTest|TestFactory|TestTemplate|Nested|Disabled|DisplayName|Testable)\b")
JVM_OPTIONS = ("-Xms16m -Xmx192m -Xss512k -XX:+UseSerialGC -XX:TieredStopAtLevel=1 "
               "-XX:ReservedCodeCacheSize=32m -XX:MaxMetaspaceSize=128m -XX:CompressedClassSpaceSize=32m "
               "-XX:ActiveProcessorCount=2 -Djdk.nio.maxCachedBufferSize=262144 -Dfile.encoding=UTF-8")
PROCESS_GUARD_CASES = (
    "prelaunch_denial_never_creates_process", "accounting_probe_failure_never_verifies_cleanup",
    "running_384_mib_line_stops_owned_job", "remaining_descendant_aborts_batch", "job_probe_failure_aborts_batch",
    "native_normal_exit_and_zero_active_processes", "native_cmd_wrapper_quotes_space_paths",
    "native_orphaned_grandchild_is_owned_and_removed", "native_kill_on_last_job_handle_close",
    "native_assignment_failure_never_runs_suspended_child", "native_resume_failure_removes_assigned_child",
)


def now():
    return datetime.now(timezone.utc).isoformat()


def sha(path):
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def save(path, value):
    path.write_text(json.dumps(value, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")


def reject_link(path):
    if path.is_symlink() or (path.stat().st_file_attributes & 0x400 if os.name == "nt" else False):
        raise RuntimeError("Linked build input is unsupported: " + str(path))


def regular_files(directory):
    reject_link(directory)
    for parent, directories, names in os.walk(directory, followlinks=False):
        directories[:] = sorted(name for name in directories if name not in ("target", "__pycache__"))
        for name in directories:
            reject_link(Path(parent) / name)
        for name in sorted(names):
            path = Path(parent) / name
            reject_link(path)
            if not path.is_file():
                raise RuntimeError("Nonregular build input: " + str(path))
            yield path


def input_hashes(directory):
    paths = []
    for name in ("pom.xml", "mvnw", "mvnw.cmd", ".gitattributes"):
        path = directory / name
        if name != ".gitattributes" or path.exists():
            reject_link(path)
            if not path.is_file():
                raise RuntimeError("Missing build input: " + str(path))
            paths.append(path)
    for name in (".mvn", *MODULES):
        base = directory / name
        if not base.is_dir():
            raise RuntimeError("Missing selected module or wrapper directory: " + str(base))
        for path in regular_files(base):
            if name in MODULES and path.parent == base and DIAGNOSTIC.fullmatch(path.name):
                continue
            paths.append(path)
    for name in SCRIPT_INPUTS:
        path = directory / "scripts" / name
        reject_link(path)
        if not path.is_file():
            raise RuntimeError("Missing locked preparation input: " + str(path))
        paths.append(path)
    return {path.relative_to(directory).as_posix(): sha(path) for path in sorted(paths)}


def selection(directory):
    selected = {}
    for bridge in BRIDGES:
        base = directory / "stargenesis-paper/src/test/java/dev/stargenesis/paper" / bridge
        matches = sorted(base.rglob("*Test.java")) if base.is_dir() else []
        if not matches:
            raise RuntimeError("Bridge tests have not been written yet: " + str(base))
        for path in matches:
            selected[path] = "stargenesis-paper"
    for module, names in CORE_TESTS.items():
        for name in names:
            selected[directory / module / "src/test/java" / (name.replace(".", "/") + ".java")] = module
    classes, cases = {}, []
    for path, module in sorted(selected.items()):
        text = JAVA_TOKEN.sub(lambda match: " " * len(match.group()), path.read_text(encoding="utf-8"))
        package = re.search(r"^\s*package\s+([\w.]+)\s*;", text, re.MULTILINE)
        declaration = re.search(r"\bclass\s+" + re.escape(path.stem) + r"\b([^\{]*)\{", text)
        methods = TEST_METHOD.findall(text)
        if (not package or not declaration or "extends" in declaration.group(1) or UNSUPPORTED_TEST.search(text)
                or not methods or len(methods) != len(set(methods))
                or len(methods) != len(re.findall(r"@Test\b", text))):
            raise RuntimeError("Cannot prove exact simple @Test inventory; extend inventory support first: " + str(path))
        identity = package.group(1) + "." + path.stem
        if identity in classes:
            raise RuntimeError("Duplicate selected test identity: " + identity)
        classes[identity] = {"module": module, "source": path.relative_to(directory).as_posix(), "methods": sorted(methods)}
        cases.extend((module, identity, method) for method in methods)
    return {"profiles": list(PROFILES), "modules": list(MODULES), "classes": dict(sorted(classes.items())),
            "cases": sorted(cases), "testCount": len(cases), "scope": "Current source only; no historical pass evidence reused."}


class MemoryStatus(ctypes.Structure):
    _fields_ = [("length", wintypes.DWORD), ("load", wintypes.DWORD),
                *[(name, ctypes.c_ulonglong) for name in ("totalPhysical", "availablePhysical", "totalPageFile",
                  "availablePageFile", "totalVirtual", "availableVirtual", "extendedVirtual")]]


class ProcessEntry(ctypes.Structure):
    _fields_ = [("dwSize", wintypes.DWORD), ("cntUsage", wintypes.DWORD), ("th32ProcessID", wintypes.DWORD),
                ("th32DefaultHeapID", ctypes.c_size_t), ("th32ModuleID", wintypes.DWORD), ("cntThreads", wintypes.DWORD),
                ("th32ParentProcessID", wintypes.DWORD), ("pcPriClassBase", wintypes.LONG), ("dwFlags", wintypes.DWORD),
                ("szExeFile", wintypes.WCHAR * 260)]


def processes():
    kernel = ctypes.WinDLL("kernel32", use_last_error=True)
    kernel.CreateToolhelp32Snapshot.argtypes = [wintypes.DWORD, wintypes.DWORD]
    kernel.CreateToolhelp32Snapshot.restype = wintypes.HANDLE
    for name in ("Process32FirstW", "Process32NextW"):
        method = getattr(kernel, name)
        method.argtypes = [wintypes.HANDLE, ctypes.POINTER(ProcessEntry)]
        method.restype = wintypes.BOOL
    kernel.CloseHandle.argtypes = [wintypes.HANDLE]
    kernel.CloseHandle.restype = wintypes.BOOL
    handle = kernel.CreateToolhelp32Snapshot(2, 0)
    if handle == ctypes.c_void_p(-1).value:
        raise ctypes.WinError(ctypes.get_last_error())
    result = {}
    try:
        entry = ProcessEntry()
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
        kernel.CloseHandle(handle)


def resource_snapshot(directory):
    value = MemoryStatus()
    value.length = ctypes.sizeof(value)
    if not ctypes.windll.kernel32.GlobalMemoryStatusEx(ctypes.byref(value)):
        raise ctypes.WinError()
    return {"physicalMiB": value.availablePhysical // 1048576, "commitMiB": value.availablePageFile // 1048576,
            "diskMiB": shutil.disk_usage(directory).free // 1048576}


def java_processes(table):
    return sorted(pid for pid, entry in table.items() if entry["name"] in ("java.exe", "javaw.exe"))


class ResourceNotAdmitted(RuntimeError):
    pass


def admission(label, maximum_seconds, binding):
    stable = 0
    deadline = time.monotonic() + maximum_seconds
    while True:
        record = {**binding, "at": now(), "label": label, "minimumPhysicalMiB": 1000, "minimumCommitMiB": 1000,
                  "minimumDiskMiB": 1024, "requiredStableSamples": 3, "sampleIntervalSeconds": 5}
        try:
            record.update(resource_snapshot(WORK), otherJavaProcesses=java_processes(processes()))
            ready = (not record["otherJavaProcesses"] and record["physicalMiB"] >= 1000
                     and record["commitMiB"] >= 1000 and record["diskMiB"] >= 1024)
        except OSError as failure:
            record["probeError"] = str(failure)
            ready = False
        stable = stable + 1 if ready else 0
        record.update(stableSamples=stable, ready=stable >= 3)
        with (WORK / "admission.jsonl").open("a", encoding="utf-8") as stream:
            stream.write(json.dumps(record) + "\n")
        if record["ready"]:
            return record
        if time.monotonic() >= deadline:
            raise ResourceNotAdmitted("Resources not admitted; no source snapshot or JVM created")
        time.sleep(5)


def require_process_guard_regression():
    try:
        report = json.loads((WORK / "test_run-result.json").read_text(encoding="utf-8"))
        cases = report.get("cases")
        expected = Counter(PROCESS_GUARD_CASES)
        if (report.get("passed") is not True or report.get("javaOrMavenStarted") is not False
                or report.get("driverSha256") != sha(WORK / "run.py")
                or report.get("testDriverSha256") != sha(WORK / "test_run.py")
                or report.get("runnerUnchanged") is not True or report.get("testDriverUnchanged") is not True
                or not isinstance(cases, list) or len(cases) != len(PROCESS_GUARD_CASES)
                or any(not isinstance(case, dict) or case.get("status") != "passed" for case in cases)
                or Counter(case.get("name") for case in cases) != expected):
            raise ValueError("Current exact native/logic process-guard regression has not passed")
    except (OSError, ValueError, TypeError, AttributeError) as failure:
        raise RuntimeError("Process guard is not verified for current runner/tests; no source snapshot or JVM created") from failure


@contextmanager
def serial_lock():
    import msvcrt
    with (WORK / "runner.lock").open("a+b") as stream:
        stream.seek(0)
        stream.write(b"0")
        stream.flush()
        stream.seek(0)
        try:
            msvcrt.locking(stream.fileno(), msvcrt.LK_NBLCK, 1)
        except OSError as failure:
            raise RuntimeError("Another upstream verification driver is already active") from failure
        try:
            yield
        finally:
            stream.seek(0)
            msvcrt.locking(stream.fileno(), msvcrt.LK_UNLCK, 1)


def capture_dependencies(repository):
    if not repository.is_dir():
        raise RuntimeError("Offline Maven repository is missing")
    artifacts = {str(path.resolve()): sha(path) for path in regular_files(repository) if path.suffix in (".jar", ".pom")}
    if not artifacts:
        raise RuntimeError("Offline Maven repository contains no cached artifacts")
    providers = {}
    coordinates = []
    for name, group, artifact in (("helstera", "dev.helstera", "helstera-api"),
                                  ("cookery", "net.kaleidoscope", "cookery-api")):
        lock = json.loads((ROOT / "scripts" / (name + "-api-lock.json")).read_text(encoding="utf-8-sig"))
        coordinates.append((name, group, artifact, lock["artifactVersion"], None))
    lock = json.loads((ROOT / "scripts/craftengine-api-lock.json").read_text(encoding="utf-8-sig"))
    for name, version in lock["artifactVersions"].items():
        artifact = "craft-engine-" + name
        coordinates.append(("craftengine-" + name, "net.momirealms", artifact, version,
                            lock["files"][artifact + "-" + lock["version"] + ".jar"]["sha256"]))
    for name, group, artifact, version, locked_sha in coordinates:
        folder = repository / group.replace(".", "/") / artifact / version
        jar, pom = (folder / (artifact + "-" + version + suffix) for suffix in (".jar", ".pom"))
        if str(jar.resolve()) not in artifacts or str(pom.resolve()) not in artifacts:
            raise RuntimeError("Current locked provider dependency is unavailable: " + name)
        document = ET.parse(pom).getroot()
        if any(document.findtext("{*}" + key) != value for key, value in
               (("groupId", group), ("artifactId", artifact), ("version", version))):
            raise RuntimeError("Cached provider POM coordinates differ: " + name)
        if locked_sha is not None and artifacts[str(jar.resolve())] != locked_sha:
            raise RuntimeError("Cached CraftEngine artifact differs from current lock: " + name)
        providers[name] = {"jar": str(jar.resolve()), "pom": str(pom.resolve()), "version": version}
    return {"artifacts": artifacts, "providers": providers,
            "scope": "Current cached JAR/POM byte hashes; no upstream rebuild or old passed-result reuse."}


def tool_hashes(jdk, maven_home):
    paths = [jdk / name for name in ("release", "bin/java.exe", "bin/javac.exe", "lib/modules")]
    for name in ("bin", "boot", "conf", "lib"):
        paths.extend(regular_files(maven_home / name))
    return {str(path.resolve()): sha(path) for path in sorted(paths)}


def cached_maven():
    properties = dict(line.strip().split("=", 1) for line in
                      (ROOT / ".mvn/wrapper/maven-wrapper.properties").read_text(encoding="utf-8").splitlines()
                      if "=" in line and not line.lstrip().startswith("#"))
    url = properties["distributionUrl"]
    archive = url.rsplit("/", 1)[-1]
    if not re.fullmatch(r"apache-maven-[0-9.]+-bin.zip", archive) or not url.isascii():
        raise RuntimeError("Unsupported wrapper distribution")
    digest = hashlib.sha256(url.encode("ascii")).hexdigest()
    maven_home = Path.home() / ".m2/wrapper/dists" / archive.removesuffix("-bin.zip") / digest
    if not (maven_home / "bin/mvn.cmd").is_file():
        raise RuntimeError("Offline Maven distribution is missing; wrapper download is not permitted")
    return maven_home


class JobBasicLimits(ctypes.Structure):
    _fields_ = [("processTime", ctypes.c_longlong), ("jobTime", ctypes.c_longlong),
                ("flags", wintypes.DWORD), ("minimumWorkingSet", ctypes.c_size_t),
                ("maximumWorkingSet", ctypes.c_size_t), ("activeProcessLimit", wintypes.DWORD),
                ("affinity", ctypes.c_size_t), ("priority", wintypes.DWORD), ("scheduling", wintypes.DWORD)]


class JobIoCounters(ctypes.Structure):
    _fields_ = [(name, ctypes.c_ulonglong) for name in
                ("readOperations", "writeOperations", "otherOperations", "readBytes", "writeBytes", "otherBytes")]


class JobExtendedLimits(ctypes.Structure):
    _fields_ = [("basic", JobBasicLimits), ("io", JobIoCounters),
                *[(name, ctypes.c_size_t) for name in ("processMemory", "jobMemory", "peakProcessMemory", "peakJobMemory")]]


class JobAccounting(ctypes.Structure):
    _fields_ = [(name, ctypes.c_longlong) for name in ("userTime", "kernelTime", "periodUserTime", "periodKernelTime")] + [
        (name, wintypes.DWORD) for name in ("pageFaults", "totalProcesses", "activeProcesses", "terminatedProcesses")]


class WindowsJobProcess:
    def __init__(self, command, source, environment, log):
        import _winapi
        import msvcrt

        self.native = _winapi
        self.kernel = ctypes.WinDLL("kernel32", use_last_error=True)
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
            method = getattr(self.kernel, name)
            method.argtypes, method.restype = arguments, result
        self.job = self.kernel.CreateJobObjectW(None, None)
        self.process, self.pid = None, None
        if not self.job:
            raise ctypes.WinError(ctypes.get_last_error())
        inherited, thread, assigned = [], None, False
        try:
            limits = JobExtendedLimits()
            limits.basic.flags = 0x2000
            if not self.kernel.SetInformationJobObject(self.job, 9, ctypes.byref(limits), ctypes.sizeof(limits)):
                raise ctypes.WinError(ctypes.get_last_error())
            startup = subprocess.STARTUPINFO()
            startup.dwFlags = subprocess.STARTF_USESTDHANDLES
            current = _winapi.GetCurrentProcess()
            with open(os.devnull, "rb") as null:
                for handle in (msvcrt.get_osfhandle(null.fileno()), msvcrt.get_osfhandle(log.fileno())):
                    inherited.append(_winapi.DuplicateHandle(current, handle, current, 0, True, _winapi.DUPLICATE_SAME_ACCESS))
                startup.hStdInput, startup.hStdOutput, startup.hStdError = inherited[0], inherited[1], inherited[1]
                startup.lpAttributeList = {"handle_list": inherited}
                application, command_line = str(command[0]), subprocess.list2cmdline(command)
                if Path(application).suffix.lower() in (".cmd", ".bat"):
                    application = str(Path(os.environ["SystemRoot"]) / "System32/cmd.exe")
                    command_line = subprocess.list2cmdline([application]) + ' /d /s /c "' + command_line + '"'
                self.process, thread, self.pid, _ = _winapi.CreateProcess(
                    application, command_line, None, None, True, 0x00000004 | subprocess.CREATE_NO_WINDOW,
                    environment, str(source), startup)
            if not self.kernel.AssignProcessToJobObject(self.job, self.process):
                raise ctypes.WinError(ctypes.get_last_error())
            assigned = True
            if self.kernel.ResumeThread(thread) != 1:
                raise ctypes.WinError(ctypes.get_last_error())
        except BaseException:
            try:
                if self.process is not None:
                    if assigned:
                        if not self.kernel.TerminateJobObject(self.job, 1):
                            raise ctypes.WinError(ctypes.get_last_error())
                    else:
                        _winapi.TerminateProcess(self.process, 1)
                    self.wait(30)
            finally:
                self.close()
            raise
        finally:
            if thread is not None:
                _winapi.CloseHandle(thread)
            for handle in inherited:
                _winapi.CloseHandle(handle)

    def poll(self):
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
        accounting = JobAccounting()
        if not self.kernel.QueryInformationJobObject(self.job, 1, ctypes.byref(accounting), ctypes.sizeof(accounting), None):
            raise ctypes.WinError(ctypes.get_last_error())
        return accounting.activeProcesses

    def owned_pids(self):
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
        if not self.kernel.TerminateJobObject(self.job, 1):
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


def stop_owned(process):
    cleanup = {"jobActiveProcessesBeforeCleanup": None, "jobActiveProcesses": None, "jobEmptyVerified": False,
               "jobTerminationRequested": False, "jobClosed": False, "jobCleanupErrors": [], "exitCode": None}
    try:
        try:
            cleanup["exitCode"] = process.poll()
            if cleanup["exitCode"] is not None:
                process.release_root()
        except OSError as failure:
            cleanup["jobCleanupErrors"].append("root-poll: " + str(failure))
        try:
            cleanup["jobActiveProcessesBeforeCleanup"] = process.active_processes()
        except OSError as failure:
            cleanup["jobCleanupErrors"].append("initial-accounting: " + str(failure))
        if cleanup["jobActiveProcessesBeforeCleanup"] != 0:
            cleanup["jobTerminationRequested"] = True
            try:
                process.terminate()
            except OSError as failure:
                cleanup["jobCleanupErrors"].append("terminate-job: " + str(failure))
        if process.process is not None:
            try:
                cleanup["exitCode"] = process.wait(30)
                process.release_root()
            except (OSError, subprocess.TimeoutExpired) as failure:
                cleanup["jobCleanupErrors"].append("root-wait: " + str(failure))
        deadline = time.monotonic() + 30
        while True:
            try:
                cleanup["jobActiveProcesses"] = process.active_processes()
            except OSError as failure:
                cleanup["jobCleanupErrors"].append("final-accounting: " + str(failure))
                break
            if cleanup["jobActiveProcesses"] == 0 or time.monotonic() >= deadline:
                break
            time.sleep(0.05)
    finally:
        try:
            process.close()
            cleanup["jobClosed"] = True
        except OSError as failure:
            cleanup["jobCleanupErrors"].append("close-handles: " + str(failure))
    cleanup["jobEmptyVerified"] = (cleanup["jobActiveProcesses"] == 0 and cleanup["jobClosed"]
                                     and not cleanup["jobCleanupErrors"])
    return cleanup


def run_guarded(command, source, environment, log, on_started=None):
    guard = {"aborted": False, "minimumAvailableMiB": 384, "minimumDiskMiB": 256, "maximumSeconds": 1200,
             "sampleIntervalSeconds": 0.5, "maximumOwnedJavaProcesses": 1,
             "minimumPhysicalMiB": None, "minimumCommitMiB": None, "minimumFreeDiskMiB": None}
    table = processes()
    initial = resource_snapshot(source)
    if java_processes(table) or min(initial["physicalMiB"], initial["commitMiB"]) < 1000 or initial["diskMiB"] < 1024:
        guard.update(aborted=True, reason="prelaunch-admission-changed", prelaunch=initial,
                     otherJavaProcesses=java_processes(table))
        return {"exitCode": None, "resourceGuard": guard}
    started = time.monotonic()
    process = WindowsJobProcess(command, source, environment, log)
    guard["pid"] = process.pid
    guard.update(processOwnership="Windows Job Object", killOnJobClose=True, assignedBeforeResume=True,
                 breakawayAllowed=False)
    try:
        if on_started is not None:
            on_started(process.pid)
        while process.poll() is None:
            try:
                sample = resource_snapshot(source)
                table = processes()
                owned = process.owned_pids()
                javas = set(java_processes(table))
                for key, name in (("minimumPhysicalMiB", "physicalMiB"), ("minimumCommitMiB", "commitMiB"),
                                  ("minimumFreeDiskMiB", "diskMiB")):
                    guard[key] = sample[name] if guard[key] is None else min(guard[key], sample[name])
                if min(sample["physicalMiB"], sample["commitMiB"]) < 384:
                    guard.update(aborted=True, reason="memory")
                elif sample["diskMiB"] < 256:
                    guard.update(aborted=True, reason="disk")
                elif javas - owned:
                    guard.update(aborted=True, reason="other-java", otherJavaProcesses=sorted(javas - owned))
                elif len(javas & owned) > 1:
                    guard.update(aborted=True, reason="unexpected-java-fork", ownedJavaProcesses=sorted(javas & owned))
                elif time.monotonic() - started >= 1200:
                    guard.update(aborted=True, reason="timeout")
            except OSError as failure:
                guard.update(aborted=True, reason="resource-probe", error=str(failure))
            if guard["aborted"]:
                break
            time.sleep(0.5)
    except BaseException:
        stop_owned(process)
        raise
    cleanup = stop_owned(process)
    exit_code = cleanup.pop("exitCode")
    guard.update(cleanup)
    if not guard["jobEmptyVerified"]:
        guard.update(aborted=True, reason="owned-process-cleanup-unverified")
    elif not guard["aborted"] and guard["jobActiveProcessesBeforeCleanup"]:
        guard.update(aborted=True, reason="owned-descendants-remained")
    return {"exitCode": exit_code, "resourceGuard": guard}


def inspect_reports(source, destination, selected, dependencies):
    expected = Counter(tuple(case) for case in selected["cases"])
    cases, reported, report_hashes, classpath = Counter(), set(), {}, {}
    totals = {key: 0 for key in ("tests", "failures", "errors", "skipped")}
    allowed_directories = {(source / module / "target" / leaf).resolve() for module in MODULES
                           for leaf in ("classes", "test-classes")}
    reports = sorted(source.glob("stargenesis-*/target/surefire-reports/TEST-*.xml"))
    for path in reports:
        relative = path.relative_to(source)
        target = destination / relative
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(path, target)
        report_hashes[relative.as_posix()] = sha(path)
        suite = ET.parse(path).getroot()
        name, module = suite.get("name", ""), relative.parts[0]
        if suite.tag != "testsuite" or name not in selected["classes"] or selected["classes"][name]["module"] != module:
            raise RuntimeError("Unexpected test suite: " + str(relative))
        if name in reported or any(child.tag not in ("properties", "testcase", "system-out", "system-err") for child in suite):
            raise RuntimeError("Duplicate or unsupported test suite: " + str(relative))
        reported.add(name)
        entries = suite.findall("testcase")
        counts = {}
        for key in totals:
            value = suite.get(key, "")
            if not re.fullmatch(r"0|[1-9][0-9]*", value):
                raise RuntimeError("Invalid test totals: " + str(relative))
            counts[key] = int(value)
            totals[key] += counts[key]
        if len(entries) != counts["tests"]:
            raise RuntimeError("Suite count differs from testcase elements: " + str(relative))
        for key, tag in (("failures", "failure"), ("errors", "error"), ("skipped", "skipped")):
            if sum(len(entry.findall(tag)) for entry in entries) != counts[key]:
                raise RuntimeError("Suite outcome counts differ: " + str(relative))
        for entry in entries:
            method = entry.get("name", "").removesuffix("()")
            identity = (module, entry.get("classname", ""), method)
            if identity not in expected or entry.get("classname") != name or any(
                    child.tag not in ("failure", "error", "skipped", "system-out", "system-err") for child in entry):
                raise RuntimeError("Unexpected, dynamic, or retried test case: " + str(identity))
            cases[identity] += 1
        properties = {item.get("name"): item.get("value", "") for item in suite.findall("properties/property")}
        raw_classpath = properties.get("surefire.test.class.path", "")
        if not raw_classpath:
            raise RuntimeError("Missing resolved test classpath: " + str(relative))
        for item in raw_classpath.split(os.pathsep):
            if not item:
                continue
            dependency = Path(item).resolve()
            if dependency.is_dir():
                if dependency not in allowed_directories:
                    raise RuntimeError("Unbound test class directory: " + item)
            elif dependency.is_file():
                digest = sha(dependency)
                if dependencies["artifacts"].get(str(dependency)) != digest:
                    raise RuntimeError("Resolved classpath dependency was not captured before execution: " + item)
                classpath[str(dependency)] = digest
            else:
                raise RuntimeError("Missing resolved test classpath entry: " + item)
    return {"tests": totals, "reports": len(reports), "cases": sorted(cases.elements()),
            "reportSha256": report_hashes, "testDependencySha256": classpath,
            "exactCaseInventory": cases == expected, "exactClassInventory": reported == set(selected["classes"]),
            "consistentReports": bool(reports) and all(count == 1 for count in cases.values())}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--prepare", action="store_true", help="Metadata only; never copies source or launches a JVM (default)")
    mode.add_argument("--run", action="store_true", help="Explicitly admit and run one current-source Maven batch")
    parser.add_argument("--label", required=True)
    parser.add_argument("--jdk", choices=("21", "25"), default="21")
    parser.add_argument("--admission-timeout", type=int, default=300)
    args = parser.parse_args()
    if os.name != "nt" or not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_.-]{0,63}", args.label):
        raise RuntimeError("This driver requires Windows and a simple new output label")
    if not 15 <= args.admission_timeout <= 3600:
        raise RuntimeError("Admission timeout must be between 15 and 3600 seconds")
    output = WORK / args.label
    if output.exists():
        raise RuntimeError("Never reuses completed or partial output; choose a new label")
    inputs = input_hashes(ROOT)
    selected = selection(ROOT)
    selected["sourceHashes"] = inputs
    driver_hash = sha(Path(__file__).resolve())
    if not args.run:
        output.mkdir()
        save(output / "selection.json", selected)
        save(output / "prepared.json", {"preparedAt": now(), "passed": False, "jvmStarted": False,
             "sourceSnapshotCreated": False, "driverSha256": driver_hash, "testCount": selected["testCount"],
             "classes": len(selected["classes"]), "sourceFiles": len(inputs), "jdk": args.jdk})
        print(json.dumps({"prepared": str(output), "tests": selected["testCount"], "jvmStarted": False}), flush=True)
        return 0
    with serial_lock():
        receipt_path = WORK / (args.label + "-admission.json")
        receipt = {"status": "admitting", "sourceManifestSha256": hashlib.sha256(json.dumps(
            inputs, sort_keys=True, separators=(",", ":")).encode("utf-8")).hexdigest(),
            "driverSha256": driver_hash, "attemptId": str(uuid.uuid4()), "label": args.label, "jdk": args.jdk,
            "startedAt": now(), "endedAt": None, "sourceSnapshotCreated": False, "jvmStarted": False}
        with receipt_path.open("x", encoding="utf-8") as stream:
            stream.write(json.dumps(receipt, indent=2, ensure_ascii=False) + "\n")
        binding = {key: receipt[key] for key in ("attemptId", "sourceManifestSha256", "driverSha256", "jdk")}
        try:
            admitted = admission(args.label, args.admission_timeout, binding)
        except ResourceNotAdmitted:
            receipt.update(status="resource-blocked", endedAt=now())
            save(receipt_path, receipt)
            raise
        except BaseException:
            receipt.update(status="admission-error", endedAt=now())
            save(receipt_path, receipt)
            raise
        receipt.update(status="admitted", endedAt=now())
        save(receipt_path, receipt)
        try:
            require_process_guard_regression()
        except BaseException:
            receipt.update(status="guard-verification-blocked", endedAt=now())
            save(receipt_path, receipt)
            raise
        if input_hashes(ROOT) != inputs or selection(ROOT) != {key: value for key, value in selected.items() if key != "sourceHashes"}:
            raise RuntimeError("Current source changed while waiting for admission; no snapshot or JVM created")
        output.mkdir()
        result = {"passed": False, "startedAt": now(), "admission": admitted, "driverSha256": driver_hash,
                  "jdk": args.jdk, "sourceFiles": len(inputs), "selectedClasses": len(selected["classes"])}
        save(output / "result.json", result)
        try:
            save(output / "selection.json", selected)
            save(output / "source-hashes.json", inputs)
            dependencies = capture_dependencies(Path.home() / ".m2/repository")
            save(output / "provider-dependencies.json", dependencies)
            jdk = ROOT.parent / ".toolchains" / ("jdk-21.0.13.0.2+1" if args.jdk == "21" else "jdk-25.0.5.0.2+1")
            tools = tool_hashes(jdk, cached_maven())
            save(output / "toolchain-hashes.json", tools)
            source = output / "source"
            source.mkdir()
            receipt["sourceSnapshotCreated"] = True
            save(receipt_path, receipt)
            for name, digest in inputs.items():
                original, target = ROOT / name, source / name
                target.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(original, target)
                if sha(target) != digest:
                    raise RuntimeError("Source changed during snapshot copy: " + name)
            if input_hashes(source) != inputs or input_hashes(ROOT) != inputs:
                raise RuntimeError("Source snapshot identity changed before compilation")
            temporary = output / "temporary"
            temporary.mkdir()
            environment = os.environ.copy()
            for key in ("JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS", "MAVEN_OPTS", "MAVEN_ARGS",
                        "MAVEN_HOME", "M2_HOME", "MVNW_REPOURL", "MVNW_USERNAME", "MVNW_PASSWORD", "MVND_HOME"):
                environment.pop(key, None)
            environment.update(JAVA_HOME=str(jdk), PATH=str(jdk / "bin") + os.pathsep + environment.get("PATH", ""),
                               TEMP=str(temporary), TMP=str(temporary), MAVEN_USER_HOME=str(Path.home() / ".m2"),
                               MAVEN_OPTS=JVM_OPTIONS, JAVA_TOOL_OPTIONS="-Xms8m -Xmx64m -Xss512k -XX:+UseSerialGC -XX:ActiveProcessorCount=2")
            command = [str(source / "mvnw.cmd"), "-B", "-ntp", "-e", "-o", "-T1", "-DforkCount=0",
                       "-P" + ",".join(PROFILES), "-Dtest=" + ",".join(selected["classes"]),
                       "-Dsurefire.failIfNoSpecifiedTests=false", "-Dmaven.compiler.fork=false",
                       "-Dmaven.compiler.compilerReuseStrategy=alwaysNew", "-Djunit.jupiter.execution.parallel.enabled=false",
                       "-pl", ",".join(MODULES), "-am", "test"]
            result.update(command=command, mavenOpts=environment["MAVEN_OPTS"], javaToolOptions=environment["JAVA_TOOL_OPTIONS"])
            save(output / "result.json", result)
            with (output / "maven.log").open("x", encoding="utf-8") as log:
                require_process_guard_regression()
                def record_started(pid):
                    receipt["jvmStarted"] = True
                    save(receipt_path, receipt)

                result.update(run_guarded(command, source, environment, log, on_started=record_started))
            save(output / "result.json", result)
            result.update(inspect_reports(source, output / "reports", selected, dependencies))
            compiled = {path.relative_to(source).as_posix(): sha(path) for module in MODULES
                        for leaf in ("classes", "test-classes")
                        for path in sorted((source / module / "target" / leaf).rglob("*")) if path.is_file()}
            save(output / "compiled-hashes.json", compiled)
            result.update(compiledFiles=len(compiled), allModulesCompiled=all(
                any(name.startswith(module + "/target/classes/") and name.endswith(".class") for name in compiled) for module in MODULES),
                sourceUnchanged=input_hashes(source) == inputs == input_hashes(ROOT),
                dependenciesUnchanged=capture_dependencies(Path.home() / ".m2/repository") == dependencies,
                toolchainUnchanged=all(sha(Path(name)) == digest for name, digest in tools.items()),
                driverUnchanged=sha(Path(__file__).resolve()) == driver_hash,
                noJvmDiagnostics=not any(DIAGNOSTIC.fullmatch(path.name) for path in source.rglob("*") if path.is_file()))
            totals = result["tests"]
            result["passed"] = (result["exitCode"] == 0 and not result["resourceGuard"]["aborted"]
                                and result["resourceGuard"].get("jobEmptyVerified", False)
                                and totals == {"tests": selected["testCount"], "failures": 0, "errors": 0, "skipped": 0}
                                and all(result[key] for key in ("exactCaseInventory", "exactClassInventory", "consistentReports",
                                    "allModulesCompiled", "sourceUnchanged", "dependenciesUnchanged", "toolchainUnchanged",
                                    "driverUnchanged", "noJvmDiagnostics")))
        except BaseException as failure:
            result.update(passed=False, verificationError=type(failure).__name__ + ": " + str(failure))
        finally:
            result["endedAt"] = now()
            save(output / "result.json", result)
        print(json.dumps({"label": args.label, "passed": result["passed"], "tests": result.get("tests"),
                          "exitCode": result.get("exitCode"), "verificationError": result.get("verificationError")}), flush=True)
        return 0 if result["passed"] else 1


if __name__ == "__main__":
    sys.dont_write_bytecode = True
    raise SystemExit(main())
