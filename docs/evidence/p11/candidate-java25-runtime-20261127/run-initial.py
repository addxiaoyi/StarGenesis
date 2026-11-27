from datetime import datetime, timezone
from pathlib import Path
import hashlib
import json
import os
import shutil
import subprocess
import time

WORK = Path(__file__).resolve().parent
REPO = WORK.parent.parent
STATE = WORK / 'sequence.json'
INPUTS = json.loads((WORK / 'inputs.json').read_text())
assert not STATE.exists()
sha = lambda p: hashlib.sha256(p.read_bytes()).hexdigest()
now = lambda: datetime.now(timezone.utc).isoformat()
state = {'lifecycle': 'running', 'coordinator_pid': os.getpid(), 'started_at': now(), 'runs': []}


def save():
    temporary = STATE.with_suffix('.tmp')
    temporary.write_text(json.dumps(state, indent=2) + '\n')
    temporary.replace(STATE)


def children(pid):
    path = Path('/proc') / str(pid) / 'task' / str(pid) / 'children'
    try:
        return [int(n) for n in path.read_text().split()]
    except FileNotFoundError:
        return []


save()
try:
    for kind in ['paper', 'folia']:
        runtime = Path('/home/add/StarGenesis/.work') / ('workshop-final-console-' + kind)
        assert 'eula=true' in (runtime / 'eula.txt').read_text()
        target = WORK / kind
        target.mkdir()
        for name in ['cache', 'libraries', 'versions']:
            shutil.copytree(runtime / name, target / name)
        (target / 'config').mkdir()
        shutil.copy2(runtime / 'config/paper-global.yml', target / 'config/paper-global.yml')
        build = 132 if kind == 'paper' else 14
        server = Path('/home/add/StarGenesis/.work/server-artifacts') / f'{kind}-1.21.11-{build}.jar'
        for mode in ['create', 'recover']:
            assert sha(WORK / 'java25.jar') == INPUTS['plugin_sha256']
            for name, digest in INPUTS['tools'].items():
                assert sha(WORK / name) == digest
            name = kind + '-' + mode
            out = WORK / name
            out.mkdir()
            command = ['python3', str(WORK / 'server_smoke.py'), '--java', '/opt/java/zulu25/bin/java',
                       '--server-jar', str(server), '--plugin-jar', str(WORK / 'java25.jar'),
                       '--directory', str(target), '--kind', kind, '--factory-mode', mode, '--accept-eula']
            row = {'kind': kind, 'mode': mode, 'started_at': now(), 'command': command,
                   'exit_code': None, 'observed_child_processes': {}}
            state['runs'].append(row)
            with (out / 'worker.log').open('x') as log:
                worker = subprocess.Popen(command, cwd=REPO, stdout=log, stderr=subprocess.STDOUT)
                row['worker_pid'] = worker.pid
                save()
                print(json.dumps({'started': name, 'worker_pid': worker.pid}), flush=True)
                while worker.poll() is None:
                    for pid in children(worker.pid):
                        try:
                            argv = (Path('/proc') / str(pid) / 'cmdline').read_bytes().replace(b'\0', b' ').decode()
                        except FileNotFoundError:
                            continue
                        row['observed_child_processes'][str(pid)] = argv
                    save()
                    time.sleep(.1)
                row['exit_code'] = worker.wait()
            for relative in ['smoke-result.json', 'smoke-console.log', 'server.properties',
                             'plugins/StarGenesis/config.yml', 'plugins/StarGenesis/factory-v1.checkpoint']:
                source = target / relative
                if source.exists():
                    destination = out / relative
                    destination.parent.mkdir(parents=True, exist_ok=True)
                    shutil.copy2(source, destination)
            result = json.loads((out / 'smoke-result.json').read_text())
            assert row['exit_code'] == 0 and result['passed'] and all(result['checks'].values())
            assert result['plugin_sha256'] == INPUTS['plugin_sha256']
            assert result['server_sha256'] == sha(server)
            assert result['log_sha256'] == sha(out / 'smoke-console.log')
            assert '25.' in result['java'] and 'allow-real-settlement: false' in (out / 'plugins/StarGenesis/config.yml').read_text()
            server_pids = [int(pid) for pid, cmd in row['observed_child_processes'].items() if ' --nogui' in cmd]
            assert len(server_pids) == 1
            row.update({'passed': True, 'checks': len(result['checks']), 'server_pid': server_pids[0],
                        'finished_at': now()})
            assert all(not Path('/proc', str(pid)).exists() for pid in [worker.pid, *map(int, row['observed_child_processes'])])
            save()
            print(json.dumps({'completed': name, 'checks': row['checks'], 'passed': True}), flush=True)
    state.update({'lifecycle': 'completed', 'finished_at': now()})
    save()
except BaseException as error:
    state.update({'lifecycle': 'failed', 'error': repr(error), 'finished_at': now()})
    save()
    raise
