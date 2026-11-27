from datetime import datetime, timezone
from pathlib import Path
import ctypes
import json
import subprocess
import time

class MemoryStatus(ctypes.Structure):
    _fields_ = [('length', ctypes.c_ulong), ('load', ctypes.c_ulong),
                ('totalPhysical', ctypes.c_ulonglong), ('availablePhysical', ctypes.c_ulonglong),
                ('totalPageFile', ctypes.c_ulonglong), ('availablePageFile', ctypes.c_ulonglong),
                ('totalVirtual', ctypes.c_ulonglong), ('availableVirtual', ctypes.c_ulonglong),
                ('extendedVirtual', ctypes.c_ulonglong)]

work = Path(__file__).resolve().parent
ready = 0
deadline = time.monotonic() + 45
with (work / 'memory-admission.jsonl').open('a', encoding='utf-8') as log:
    while time.monotonic() < deadline:
        java_count = int(subprocess.check_output(['powershell', '-NoProfile', '-Command',
            '(Get-Process -Name java -ErrorAction SilentlyContinue | Measure-Object).Count'], text=True).strip())
        memory = MemoryStatus()
        memory.length = ctypes.sizeof(memory)
        assert ctypes.windll.kernel32.GlobalMemoryStatusEx(ctypes.byref(memory))
        row = {'at': datetime.now(timezone.utc).isoformat(), 'javaProcesses': java_count,
               'physicalMiB': memory.availablePhysical // (1024 * 1024),
               'commitMiB': memory.availablePageFile // (1024 * 1024)}
        row['ready'] = java_count == 0 and min(row['physicalMiB'], row['commitMiB']) >= 1800
        log.write(json.dumps(row) + '\n')
        log.flush()
        ready = ready + 1 if row['ready'] else 0
        if ready >= 2:
            print(json.dumps(row))
            raise SystemExit(0)
        time.sleep(5)
print(json.dumps(row))
raise SystemExit(2)
