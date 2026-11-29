from datetime import datetime, timezone
from pathlib import Path
import ctypes
from ctypes import wintypes
import json, shutil, time

class Memory(ctypes.Structure):
    _fields_ = [('length',ctypes.c_ulong),('load',ctypes.c_ulong),*[(name,ctypes.c_ulonglong) for name in ('totalPhysical','availablePhysical','totalPageFile','availablePageFile','totalVirtual','availableVirtual','extendedVirtual')]]

def memory():
    value = Memory(); value.length = ctypes.sizeof(value)
    assert ctypes.windll.kernel32.GlobalMemoryStatusEx(ctypes.byref(value))
    return value.availablePhysical // 1048576, value.availablePageFile // 1048576

class ProcessEntry(ctypes.Structure):
    _fields_=[('dwSize',wintypes.DWORD),('cntUsage',wintypes.DWORD),('th32ProcessID',wintypes.DWORD),
              ('th32DefaultHeapID',ctypes.c_size_t),('th32ModuleID',wintypes.DWORD),('cntThreads',wintypes.DWORD),
              ('th32ParentProcessID',wintypes.DWORD),('pcPriClassBase',wintypes.LONG),('dwFlags',wintypes.DWORD),
              ('szExeFile',wintypes.WCHAR*260)]

def java_count():
    kernel=ctypes.WinDLL('kernel32',use_last_error=True)
    kernel.CreateToolhelp32Snapshot.argtypes=[wintypes.DWORD,wintypes.DWORD]
    kernel.CreateToolhelp32Snapshot.restype=wintypes.HANDLE
    for name in ('Process32FirstW','Process32NextW'):
        method=getattr(kernel,name);method.argtypes=[wintypes.HANDLE,ctypes.POINTER(ProcessEntry)];method.restype=wintypes.BOOL
    kernel.CloseHandle.argtypes=[wintypes.HANDLE];kernel.CloseHandle.restype=wintypes.BOOL
    handle=kernel.CreateToolhelp32Snapshot(2,0)
    if handle==ctypes.c_void_p(-1).value:raise ctypes.WinError(ctypes.get_last_error())
    count=0
    try:
        entry=ProcessEntry();entry.dwSize=ctypes.sizeof(entry)
        if not kernel.Process32FirstW(handle,ctypes.byref(entry)):raise ctypes.WinError(ctypes.get_last_error())
        while True:
            if entry.szExeFile.lower() in ('java.exe','javaw.exe'):count+=1
            if not kernel.Process32NextW(handle,ctypes.byref(entry)):
                error=ctypes.get_last_error()
                if error!=18:raise ctypes.WinError(error)
                break
    finally:kernel.CloseHandle(handle)
    return count

def admission(work, label):
    deadline = time.monotonic() + 300
    stable = 0
    while True:
        physical, commit = memory()
        try: count = java_count(); error = None
        except OSError as failure: count = -1; error = str(failure)
        disk = shutil.disk_usage(work).free // 1048576
        ready = count == 0 and min(physical, commit) >= 1000 and disk >= 1024
        stable = stable + 1 if ready else 0
        record = dict(physicalMiB=physical, commitMiB=commit, otherJavaProcesses=count, minimumMiB=1000,
            stableSamples=stable, requiredStableSamples=3, diskMiB=disk, minimumDiskMiB=1024,
            processProbe='Win32 Toolhelp32Snapshot', processProbeError=error)
        with (work / 'admission.jsonl').open('a', encoding='utf-8') as stream:
            stream.write(json.dumps(dict(at=datetime.now(timezone.utc).isoformat(), label=label, **record)) + '\n')
        if stable >= 3: return record
        if time.monotonic() >= deadline:
            print(json.dumps(dict(notStarted=True, label=label, admission=record)), flush=True)
            raise SystemExit(2)
        time.sleep(5)
