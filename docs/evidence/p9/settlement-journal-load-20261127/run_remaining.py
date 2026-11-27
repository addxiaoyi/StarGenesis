from pathlib import Path
import hashlib
import json
import os
import subprocess
import time

work = Path(__file__).resolve().parent
plan = json.loads((work / 'plan-02.json').read_text())
state = {'pid': os.getpid(), 'started_at': time.time(), 'lifecycle': 'running', 'runs': []}
path = work / 'sequence-02.json'
assert not path.exists()


def save():
    temporary = path.with_suffix('.tmp')
    temporary.write_text(json.dumps(state, indent=2) + '\n')
    temporary.replace(path)


save()
try:
    for kind, command in plan['tasks'].items():
        assert hashlib.sha256((work / 'plugin.jar').read_bytes()).hexdigest() == plan['plugin_sha256']
        assert hashlib.sha256((work / 'source/settlement_journal_load.py').read_bytes()).hexdigest() == plan['script_sha256']
        row = {'kind': kind, 'command': command, 'started_at': time.time()}
        state['runs'].append(row)
        with (work / (kind + '-02-worker.log')).open('x') as output:
            child = subprocess.Popen(command, stdout=output, stderr=subprocess.STDOUT)
            row['pid'] = child.pid
            save()
            row['exit_code'] = child.wait()
        row['finished_at'] = time.time()
        save()
        assert row['exit_code'] == 0, kind
        print(json.dumps(row), flush=True)
    state.update(lifecycle='completed', finished_at=time.time())
    save()
except BaseException as error:
    state.update(lifecycle='failed', error=repr(error))
    save()
    raise
