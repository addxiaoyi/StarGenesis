"""Wait for the preceding queue and review; run each stage only once."""
from pathlib import Path
from datetime import datetime, timezone
import hashlib
import json
import os
import subprocess
import time
from verify_inputs import verify

work = Path(__file__).resolve().parent
repo = work.parents[1]
previous = repo / '.work/async-candidate-benchmarks-20261127'
path = work / 'queue.json'
verify()
state = {'pid': os.getpid(), 'started_at': datetime.now(timezone.utc).isoformat(),
         'state': 'waiting-for-preceding-queue', 'predecessor': str(previous)}
with path.open('x') as stream:
    json.dump(state, stream, indent=2)
    stream.write('\n')


def save():
    tmp = path.with_suffix('.tmp')
    tmp.write_text(json.dumps(state, indent=2) + '\n')
    tmp.replace(path)


def run(script):
    verify()
    with (work / (script.removesuffix('.py') + '-worker.log')).open('x') as output:
        result = subprocess.run(['python3', '-B', str(work / script)], cwd=repo,
                                stdout=output, stderr=subprocess.STDOUT)
    assert result.returncode == 0, script


try:
    while True:
        queue = json.loads((previous / 'queue.json').read_text())
        assert queue['state'] != 'failed', queue.get('error')
        if queue['state'] == 'completed' and queue.get('passed') is True:
            sequence = json.loads((previous / 'sequence.json').read_text())
            assert sequence['lifecycle'] == 'completed' and sequence['portable_audits_consistent']
            pids = {queue['pid'], sequence['coordinator_pid']}
            for row in sequence['profiles']:
                pids.update([row['worker_pid'], row['server_pid']])
            if all(not Path('/proc', str(pid)).exists() for pid in pids):
                manifest = repo / 'docs/evidence/p11/async-candidate-benchmarks-20261127.json'
                audit = json.loads(manifest.with_name(manifest.stem + '-audit.json').read_text())
                assert audit['passed'] and audit['portable_audit']['consistent']
                assert audit['manifest_sha256'] == hashlib.sha256(manifest.read_bytes()).hexdigest()
                break
        time.sleep(10)
    state['predecessor_sequence_sha256'] = hashlib.sha256((previous / 'sequence.json').read_bytes()).hexdigest()
    state['predecessor_manifest_sha256'] = hashlib.sha256(manifest.read_bytes()).hexdigest()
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
    print('Completed four profiles, preserved outcomes, archived and reviewed.', flush=True)
except BaseException as error:
    state.update(state='failed', error=repr(error))
    save()
    raise
