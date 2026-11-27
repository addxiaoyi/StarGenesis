"""Resume stopped, incomplete queues with the original hash-frozen scripts."""
from datetime import datetime, timezone
from pathlib import Path
import hashlib
import json
import os
import subprocess

work = Path(__file__).resolve().parent
repo = work.parents[1]
record = json.loads((work / 'interruption.json').read_text())
output = work / 'launch.json'
assert not output.exists(), 'Inspect an existing launch; never launch twice.'
assert all(not Path('/proc', str(pid)).exists() for pid in record['pids_observed_absent'])
folders = {label: repo / '.work' / (label + '-candidate-benchmarks-20261127')
           for label in ['async', 'export']}
for label, folder in folders.items():
    assert not (folder / 'queue.json').exists() and not (folder / 'sequence.json').exists()
    for name, digest in record['inputs'][label].items():
        assert hashlib.sha256((folder / name).read_bytes()).hexdigest() == digest, (label, name)
    assert (folder / 'interruption-01/queue.json').is_file()

preflight = subprocess.run(['python3', '-B', str(folders['export'] / 'verify_inputs.py')],
                           cwd=repo, capture_output=True, text=True)
(work / 'resume-preflight.stdout').write_text(preflight.stdout)
(work / 'resume-preflight.stderr').write_text(preflight.stderr)
assert preflight.returncode == 0

state = {'started_at': datetime.now(timezone.utc).isoformat(), 'launcher_pid': os.getpid(),
         'launches': [], 'strategy': 'New process sessions, closed inherited stdin and file-backed output; original frozen scripts unchanged.'}


def save():
    temp = output.with_suffix('.tmp')
    temp.write_text(json.dumps(state, indent=2) + '\n')
    temp.replace(output)


save()
for label, folder in folders.items():
    command = ['python3', '-B', str(folder / 'run_after_previous.py')]
    log = folder / 'resume-01-worker.log'
    with log.open('x') as stream:
        child = subprocess.Popen(command, cwd=repo, stdin=subprocess.DEVNULL,
                                 stdout=stream, stderr=subprocess.STDOUT,
                                 close_fds=True, start_new_session=True)
    state['launches'].append({'queue': label, 'pid': child.pid, 'command': command,
                              'log': str(log), 'started_at': datetime.now(timezone.utc).isoformat()})
    save()
print(json.dumps(state, indent=2))
