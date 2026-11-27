"""Observe only this batch's process metadata; never change or signal a process."""
import json
import os
from pathlib import Path
import sys
import time

work = Path(__file__).resolve().parent
task = sys.argv[1] if len(sys.argv) > 1 else 'protocol-paper-01'
output = 'observed-owned-processes-resumed.json' if len(sys.argv) > 1 else 'observed-owned-processes.json'
coordinator = json.loads((work / (task + '-worker.json')).read_text())['coordinator_pid']
result = {'started_at': time.time(), 'coordinator_pid': coordinator, 'observed': {},
          'scope': 'Read-only process metadata observed from this point; no command arguments or environment retained.'}

def current(pid):
    try:
        raw = Path('/proc', str(pid), 'stat').read_text().rsplit(')', 1)[1].split()
        return {'pid': pid, 'parent_pid': int(raw[1]), 'start_ticks': int(raw[19])}
    except (OSError, IndexError, ValueError):
        return None

while True:
    for proc in Path('/proc').iterdir():
        if not proc.name.isdigit() or int(proc.name) == os.getpid():
            continue
        try:
            command = (proc / 'cmdline').read_bytes()
            cwd = (proc / 'cwd').resolve()
            owned = str(work).encode() in command or str(work.relative_to(work.parents[1])).encode() in command
            owned = owned or cwd == work or work in cwd.parents
            if owned:
                record = current(int(proc.name))
                if record:
                    record['program'] = Path(os.fsdecode(command.split(b'\0')[0])).name
                    result['observed'].setdefault(proc.name, record)
        except (OSError, ValueError):
            pass
    if current(coordinator) is None:
        result['finished_at'] = time.time()
        result['still_running'] = [int(pid) for pid, r in result['observed'].items()
                                   if (now := current(int(pid))) and now['start_ticks'] == r['start_ticks']]
    (work / output).write_text(json.dumps(result, indent=2) + '\n')
    if 'finished_at' in result:
        break
    time.sleep(3)
print(json.dumps({'observed': len(result['observed']), 'still_running': result['still_running']}))
