"""Local Windows orchestration checks; never starts a candidate on import."""
from datetime import datetime, timezone
from pathlib import Path
import ctypes
from ctypes import wintypes
import json, shutil, subprocess, tempfile, time
from collections import Counter
import xml.etree.ElementTree as ET

import build_release_candidate as builder


def read(path):
    return json.loads(path.read_text(encoding='utf-8-sig'))


def load_expectation(root, work, profiles):
    contract = read(work / 'test-expectation.json')
    if contract['profiles'] != list(profiles) or contract['sourceHashes'] != builder.build_input_hashes(root, profiles):
        raise RuntimeError('Test expectation is stale: selected profiles or current build inputs changed')
    evidence = root / contract['evidence']
    if builder.sha256(evidence) != contract['evidenceSha256']:
        raise RuntimeError('Test baseline evidence changed')
    baseline = read(evidence)
    if not baseline['passed'] or set(baseline['java']) != {'21', '25'}:
        raise RuntimeError('Both verified JDK test inventories are required')
    first, second = baseline['java']['21'], baseline['java']['25']
    cases = first['cases']
    totals = first['allProfiles']
    if (cases != second['cases'] or totals != second['allProfiles'] or not cases
            or any(len(case) != 2 or not all(isinstance(value, str) and value for value in case) for case in cases)
            or len({tuple(case) for case in cases}) != len(cases)
            or totals != dict(reports=len({case[0] for case in cases}), tests=len(cases), failures=0, errors=0, skipped=0)):
        raise RuntimeError('Test baseline cases or totals are inconsistent')
    for record in (first, second):
        for name, digest in record['sourceArchives'].items():
            if builder.sha256(root / name) != digest:
                raise RuntimeError('Test baseline archive changed: ' + name)
    return dict(tests=totals, cases=cases, evidence=contract['evidence'], evidenceSha256=contract['evidenceSha256'],
                sourceHashes=contract['sourceHashes'])


def check_reports(sources, reports, expected, profiles):
    # Reuse production validation on copies; never rename or edit archived reports.
    with tempfile.TemporaryDirectory(prefix='stargenesis-candidate-report-check-') as temporary:
        root = Path(temporary)
        for module in builder.selected_modules(profiles):
            shutil.copytree(sources / module / 'src/test/java', root / module / 'src/test/java')
            shutil.copytree(reports / module, root / module / 'target/surefire-reports')
        if builder.test_totals(root, builder.selected_modules(profiles)) != expected['tests']:
            raise RuntimeError('Candidate report totals do not match the verified baseline')
        normalize = lambda name: name[:-2] if name.endswith('()') else name
        actual = Counter((case.get('classname'), normalize(case.get('name'))) for report in root.glob('*/target/surefire-reports/TEST-*.xml')
                         for case in ET.parse(report).getroot().findall('testcase'))
        wanted = Counter((case[0], normalize(case[1])) for case in expected['cases'])
        if actual != wanted:
            raise RuntimeError('Candidate test identities do not match the verified baseline')


class MemoryStatus(ctypes.Structure):
    _fields_ = [('length', wintypes.DWORD), ('load', wintypes.DWORD),
                *[(name, ctypes.c_ulonglong) for name in ('totalPhysical', 'availablePhysical',
                  'totalPageFile', 'availablePageFile', 'totalVirtual', 'availableVirtual', 'extendedVirtual')]]


class ProcessEntry(ctypes.Structure):
    _fields_ = [('dwSize', wintypes.DWORD), ('cntUsage', wintypes.DWORD), ('th32ProcessID', wintypes.DWORD),
                ('th32DefaultHeapID', ctypes.c_size_t), ('th32ModuleID', wintypes.DWORD), ('cntThreads', wintypes.DWORD),
                ('th32ParentProcessID', wintypes.DWORD), ('pcPriClassBase', wintypes.LONG), ('dwFlags', wintypes.DWORD),
                ('szExeFile', wintypes.WCHAR * 260)]


def snapshot(directory):
    value = MemoryStatus(); value.length = ctypes.sizeof(value)
    if not ctypes.windll.kernel32.GlobalMemoryStatusEx(ctypes.byref(value)):
        raise ctypes.WinError()
    return dict(physicalMiB=value.availablePhysical // 1048576, commitMiB=value.availablePageFile // 1048576,
                diskMiB=shutil.disk_usage(directory).free // 1048576)


def java_count():
    kernel = ctypes.WinDLL('kernel32', use_last_error=True)
    kernel.CreateToolhelp32Snapshot.argtypes = [wintypes.DWORD, wintypes.DWORD]
    kernel.CreateToolhelp32Snapshot.restype = wintypes.HANDLE
    for name in ('Process32FirstW', 'Process32NextW'):
        method = getattr(kernel, name)
        method.argtypes = [wintypes.HANDLE, ctypes.POINTER(ProcessEntry)]; method.restype = wintypes.BOOL
    kernel.CloseHandle.argtypes = [wintypes.HANDLE]; kernel.CloseHandle.restype = wintypes.BOOL
    handle = kernel.CreateToolhelp32Snapshot(2, 0)
    if handle == ctypes.c_void_p(-1).value:
        raise ctypes.WinError(ctypes.get_last_error())
    count = 0
    try:
        entry = ProcessEntry(); entry.dwSize = ctypes.sizeof(entry)
        if not kernel.Process32FirstW(handle, ctypes.byref(entry)):
            raise ctypes.WinError(ctypes.get_last_error())
        while True:
            if entry.szExeFile.lower() in ('java.exe', 'javaw.exe'): count += 1
            if not kernel.Process32NextW(handle, ctypes.byref(entry)):
                if ctypes.get_last_error() != 18: raise ctypes.WinError(ctypes.get_last_error())
                return count
    finally:
        kernel.CloseHandle(handle)


def wait_for_headroom(work, label, minimum_mib=1400, minimum_disk_mib=2048, maximum_seconds=300):
    deadline = time.monotonic() + maximum_seconds
    stable = 0
    while True:
        record = dict(at=datetime.now(timezone.utc).isoformat(), label=label,
                      minimumMiB=minimum_mib, minimumDiskMiB=minimum_disk_mib, requiredStableSamples=3)
        try:
            record.update(snapshot(work), otherJavaProcesses=java_count())
            ready = (record['otherJavaProcesses'] == 0 and min(record['physicalMiB'], record['commitMiB']) >= minimum_mib
                     and record['diskMiB'] >= minimum_disk_mib)
        except OSError as failure:
            record.update(probeError=str(failure)); ready = False
        stable = stable + 1 if ready else 0
        record.update(stableSamples=stable, ready=stable >= 3)
        with (work / 'build-admission.jsonl').open('a', encoding='utf-8') as log:
            log.write(json.dumps(record) + '\n')
        if record['ready']: return record
        if time.monotonic() >= deadline:
            raise RuntimeError('Resources not admitted; no build started: ' + json.dumps(record))
        time.sleep(5)


def stop_owned(process, log):
    # Keep the Popen handle alive and recheck it; never use /IM or enumerate other chats' processes.
    if process.poll() is not None: return None
    stopped = subprocess.run(['taskkill', '/PID', str(process.pid), '/T', '/F'],
                             stdout=log, stderr=subprocess.STDOUT, timeout=30)
    process.wait(timeout=30)
    return stopped.returncode


def run_guarded(command, cwd, env, log, minimum_mib=384, minimum_disk_mib=256, maximum_seconds=3600):
    guard = dict(sampleIntervalSeconds=0.25, minimumAvailableMiB=minimum_mib,
                 minimumDiskMiB=minimum_disk_mib, maximumSeconds=maximum_seconds, aborted=False,
                 minimumPhysicalMiB=None, minimumCommitMiB=None, minimumFreeDiskMiB=None)
    started = time.monotonic()
    process = subprocess.Popen(command, cwd=cwd, env=env, stdout=log, stderr=subprocess.STDOUT)
    guard['pid'] = process.pid
    try:
        while process.poll() is None:
            try:
                sample = snapshot(cwd)
                for key, name in (('minimumPhysicalMiB', 'physicalMiB'), ('minimumCommitMiB', 'commitMiB'), ('minimumFreeDiskMiB', 'diskMiB')):
                    guard[key] = sample[name] if guard[key] is None else min(guard[key], sample[name])
                if min(sample['physicalMiB'], sample['commitMiB']) < minimum_mib:
                    guard.update(aborted=True, reason='memory')
                elif sample['diskMiB'] < minimum_disk_mib:
                    guard.update(aborted=True, reason='disk')
                elif time.monotonic() - started >= maximum_seconds:
                    guard.update(aborted=True, reason='timeout')
            except OSError as failure:
                guard.update(aborted=True, reason='resource-probe', error=str(failure))
            if guard['aborted']:
                guard['stopExitCode'] = stop_owned(process, log)
                break
            time.sleep(0.25)
    except BaseException:
        stop_owned(process, log)
        raise
    return dict(exitCode=process.returncode, resourceGuard=guard)
