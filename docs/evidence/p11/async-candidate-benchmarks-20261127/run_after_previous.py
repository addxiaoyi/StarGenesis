"""Run exactly once after the preceding benchmark sequence and its archive have completed."""
from pathlib import Path
from datetime import datetime, timezone
import hashlib
import json
import os
import subprocess
import time

work = Path(__file__).resolve().parent
repo = work.parents[1]
previous = repo / '.work/durable-candidate-benchmarks-20261127'
path = work / 'queue.json'
assert not path.exists()
state = {'pid': os.getpid(), 'started_at': datetime.now(timezone.utc).isoformat(),
         'state': 'waiting-for-preceding-sequence', 'predecessor': str(previous)}


def save():
    tmp = path.with_suffix('.tmp')
    tmp.write_text(json.dumps(state, indent=2) + '\n')
    tmp.replace(path)


def run(script):
    with (work / (script.removesuffix('.py') + '-worker.log')).open('x') as output:
        result = subprocess.run(['python3', '-B', str(work / script)], cwd=repo,
                                stdout=output, stderr=subprocess.STDOUT)
    assert result.returncode == 0, script


save()
try:
    while True:
        sequence = json.loads((previous / 'sequence.json').read_text())
        finalization = json.loads((previous / 'finalization.json').read_text())
        assert sequence['lifecycle'] != 'failed', sequence.get('error')
        assert finalization['state'] != 'failed', finalization.get('error')
        if (sequence['lifecycle'] == 'completed' and finalization.get('passed') is True
                and not Path('/proc', str(sequence['coordinator_pid'])).exists()
                and not Path('/proc', str(finalization['pid'])).exists()):
            break
        time.sleep(10)
    state['predecessor_sequence_sha256'] = hashlib.sha256((previous / 'sequence.json').read_bytes()).hexdigest()
    state['predecessor_finished_at'] = sequence['finished_at']
    state['state'] = 'measuring'
    save()
    run('run_sequence.py')
    state['state'] = 'archiving'
    save()
    run('archive_completed.py')
    run('relocate_archive.py')
    state.update(state='completed', passed=True, finished_at=datetime.now(timezone.utc).isoformat())
    save()
    print('Completed all four profiles, preserved recorded outcomes, archived and relocated audits.', flush=True)
except BaseException as error:
    state.update(state='failed', error=repr(error))
    save()
    raise
