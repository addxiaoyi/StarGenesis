"""Wait for the existing sequence, then archive and audit once; never start a replacement run."""
import datetime
import json
from pathlib import Path
import subprocess
import time
from run import WORK, ROOT, run

state_path = WORK / 'sequence-state.json'
sequence_pid = json.loads(state_path.read_text())['pid']
while True:
    state = json.loads(state_path.read_text())
    assert state['pid'] == sequence_pid
    if state['lifecycle'] in ['completed', 'failed'] and not Path('/proc', str(sequence_pid)).exists(): break
    if not Path('/proc', str(sequence_pid)).exists():
        raise AssertionError('Existing sequence exited without a terminal state; do not restart it')
    time.sleep(5)
assert state['lifecycle'] == 'completed', state
while 'exit_code' not in json.loads((WORK / 'runtime-sequence-command.json').read_text()): time.sleep(.2)
assert json.loads((WORK / 'runtime-sequence-command.json').read_text())['exit_code'] == 0
run('historical-review', ['python3', '-B', str(WORK / 'historical_review.py')])
run('module-boundaries', ['python3', '-B', 'scripts/check_boundaries.py'])
run('source-whitespace', ['git', 'diff', '--check'])
run('heap-plot', ['python3', '-B', str(WORK / 'plot_heap.py'), str(WORK)])
run('archive-batch', ['python3', '-B', str(WORK / 'archive.py')])
base = ROOT / 'docs/evidence/p11/personal-heap-gate-20261129'
command = ['python3', '-B', str(base / 'audit_evidence.py'), str(base)]
record = dict(command=command, cwd='/', started_utc=datetime.datetime.now(datetime.timezone.utc).isoformat())
with (WORK / 'portable-audit-result.json').open('x') as output, (WORK / 'portable-audit-error.log').open('x') as error:
    process = subprocess.Popen(command, cwd='/', stdout=output, stderr=error)
    record['pid'] = process.pid
    (WORK / 'portable-audit-command.json').write_text(json.dumps(record, indent=2) + '\n')
    record['exit_code'] = process.wait()
record['finished_utc'] = datetime.datetime.now(datetime.timezone.utc).isoformat()
(WORK / 'portable-audit-command.json').write_text(json.dumps(record, indent=2) + '\n')
assert record['exit_code'] == 0, (WORK / 'portable-audit-error.log').read_text()
print('Sequence, runtime recovery, archive and portable audit complete.', flush=True)
