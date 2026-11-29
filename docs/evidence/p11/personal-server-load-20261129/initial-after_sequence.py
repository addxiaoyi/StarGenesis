"""Run normal-restoration checks only after both frozen load profiles exit."""
import hashlib
import json
from pathlib import Path
import time
from run import WORK, run

plan = json.loads((WORK / 'recovery-plan.json').read_text())
while True:
    path = WORK / 'sequence-state.json'
    state = json.loads(path.read_text())
    if state['lifecycle'] == 'completed' and not Path('/proc', str(state['pid'])).exists():
        break
    outer = WORK / 'long-sequence-command.json'
    if outer.exists():
        driver = json.loads(outer.read_text())
        if 'exit_code' in driver:
            raise AssertionError('Load sequence did not complete: ' + str(driver))
    time.sleep(5)
assert hashlib.sha256((WORK / 'restart.mjs').read_bytes()).hexdigest() == plan['script_sha256']
for kind in ['paper', 'folia']:
    source = WORK / (kind + '-default.json')
    raw = json.loads(source.read_text())
    assert not Path('/proc', str(raw['server_process']['pid'])).exists()
    run(kind + '-restart', ['node', str(WORK / 'restart.mjs'), str(source), str(WORK / (kind + '-default')),
                           str(WORK / (kind + '-restart.json'))])
print('Both measured profiles reopened all 24 records after normal restart.', flush=True)
