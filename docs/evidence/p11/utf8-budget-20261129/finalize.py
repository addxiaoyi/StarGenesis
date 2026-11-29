import datetime
import json
from pathlib import Path
import subprocess
import sys
import time
from run import ROOT, WORK, run

record = WORK / 'measurement-command.json'
while True:
    state = json.loads(record.read_text())
    if 'exit_code' in state:
        assert state['exit_code'] == 0, state
        assert not Path('/proc', str(state['pid'])).exists()
        break
    assert Path('/proc', str(state['pid'])).exists(), 'Existing measurement stopped without an outcome'
    time.sleep(2)
run('measurement-summary', [sys.executable, '-B', str(WORK / 'summarize.py')])
run('runtime-sequence', [sys.executable, '-B', str(WORK / 'runtime.py')])
run('archive-batch', [sys.executable, '-B', str(WORK / 'archive.py')])
base = ROOT / 'docs/evidence/p11/utf8-budget-20261129'
command = [sys.executable, '-B', str(base / 'audit_evidence.py'), str(base)]
info = dict(command=command, cwd='/', started_utc=datetime.datetime.now(datetime.timezone.utc).isoformat())
with (WORK / 'portable-audit-result.json').open('x') as output, (WORK / 'portable-audit-error.log').open('x') as error:
    process = subprocess.Popen(command, cwd='/', stdout=output, stderr=error)
    info['pid'] = process.pid
    (WORK / 'portable-audit-command.json').write_text(json.dumps(info, indent=2) + '\n')
    info['exit_code'] = process.wait()
info['finished_utc'] = datetime.datetime.now(datetime.timezone.utc).isoformat()
(WORK / 'portable-audit-command.json').write_text(json.dumps(info, indent=2) + '\n')
assert info['exit_code'] == 0, (WORK / 'portable-audit-error.log').read_text()
print('Measurement, runtime recovery and portable archive audit complete.', flush=True)
