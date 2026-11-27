"""Finish the existing rehearsal once, without rebuilding or starting runtime checks."""
from datetime import datetime, timezone
from pathlib import Path
import json
import os
import subprocess
import time

WORK = Path(__file__).resolve().parent
REPO = WORK.parents[1]
STATE = WORK / 'finalization.json'
now = lambda: datetime.now(timezone.utc).isoformat()
state = {'pid': os.getpid(), 'started_at': now(), 'state': 'waiting-for-existing-build', 'steps': []}
with STATE.open('x') as output:
    json.dump(state, output, indent=2)
    output.write('\n')


def save():
    temporary = STATE.with_suffix('.tmp')
    temporary.write_text(json.dumps(state, indent=2) + '\n')
    temporary.replace(STATE)


try:
    exercise = json.loads((WORK / 'distribution-exercise.json').read_text())
    assert exercise['passed']
    while True:
        build = json.loads((WORK / 'state.json').read_text())
        assert build['lifecycle'] != 'failed', build.get('error')
        if build['lifecycle'] == 'completed':
            assert build['passed']
            if not Path('/proc', str(build['coordinator_pid'])).exists():
                break
        else:
            assert Path('/proc', str(build['coordinator_pid'])).exists(), 'Build ended without a final state'
        time.sleep(10)
    for script in ['archive_completed.py', 'relocate_audit.py']:
        state['state'] = script.removesuffix('.py')
        step = {'script': script, 'started_at': now()}
        state['steps'].append(step)
        save()
        with (WORK / ('finalize-' + script.removesuffix('.py') + '.log')).open('x') as output:
            process = subprocess.Popen(['python3', '-B', str(WORK / script)], cwd=REPO,
                                       stdout=output, stderr=subprocess.STDOUT)
            step['pid'] = process.pid
            save()
            step['exit_code'] = process.wait()
        step['finished_at'] = now()
        save()
        assert step['exit_code'] == 0, script + ' failed; retain the existing outputs before resuming'
    state.update(state='completed', passed=True, finished_at=now())
    save()
    print(json.dumps(state, indent=2), flush=True)
except BaseException as error:
    state.update(state='failed', passed=False, finished_at=now(), error=repr(error))
    save()
    raise
