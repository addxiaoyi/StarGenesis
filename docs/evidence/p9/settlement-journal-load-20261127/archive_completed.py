from pathlib import Path
import hashlib
import json
import re
import shutil
import time
import zipfile

work = Path(__file__).resolve().parent
repo = work.parents[1]
dest = repo / 'docs/evidence/p9/settlement-journal-load-20261127'
assert not dest.exists() and not dest.with_suffix('.json').exists()
plan = json.loads((work / 'plan-02.json').read_text())
sequence = json.loads((work / 'sequence-02.json').read_text())
assert sequence['lifecycle'] == 'completed'
pids = {sequence['pid'], json.loads((work / 'sequence.json').read_text())['pid']}
folders = [('initial-failure', work / 'paper')]
for kind, command in plan['tasks'].items():
    folders.append(('review/' + kind, Path(command[command.index('--directory') + 1])))
for _, folder in folders:
    raw = json.loads((folder / 'result.json').read_text())
    pids.update(raw[k] for k in ['worker_pid', 'tracer_pid', 'server_pid', 'thread_probe_pid'])
observed = {'observed_at': time.time(), 'processes': [
    {'pid': pid, 'present_at_observation': Path('/proc', str(pid)).exists()} for pid in sorted(pids)]}
assert all(not row['present_at_observation'] for row in observed['processes'])
(work / 'owned-processes.json').write_text(json.dumps(observed, indent=2) + '\n')


def copy(path, name):
    assert path.is_file() and not path.is_symlink()
    content = path.read_bytes()
    assert not re.search(rb'-----BEGIN (?:RSA |EC |ENCRYPTED )?PRIVATE KEY-----\r?\n[A-Za-z0-9+/=\r\n]+-----END ', content)
    target = dest / name
    target.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(path, target)


for path in work.iterdir():
    if path.is_file() and path.suffix in ['.json', '.py', '.txt', '.log']:
        copy(path, path.name)
for path in (work / 'source').iterdir():
    copy(path, 'source/' + path.name)
for name, folder in folders:
    for path in folder.iterdir():
        if path.is_file() and (path.name in ['result.json', 'events.json', 'server.log', 'thread-dump.txt', 'server.properties']
                               or path.name.startswith('trace.')):
            copy(path, name + '/' + path.name)
    copy(folder / 'plugins/StarGenesis/config.yml', name + '/plugin-config.yml')
with zipfile.ZipFile(plan['fixture_path']) as source, zipfile.ZipFile(dest / 'maximum-fixtures.zip', 'x', compression=zipfile.ZIP_DEFLATED) as target:
    prefix = 'maximum-01/audit-read-4096/settlement-recovery/'
    for info in source.infolist():
        if info.filename.startswith(prefix):
            target.writestr(info.filename[len(prefix):], source.read(info))
record = {'archive_directory': dest.name, 'created_at': time.time(), 'source_commit': plan['source_commit'],
          'plugin_sha256': plan['plugin_sha256'],
          'scope': 'Java 21 Paper/Folia maximum journal scan tracing on the frozen async candidate. All original failure data and every traced command sample are retained. No benchmark or target-hardware claim.',
          'files': {str(p.relative_to(dest)): hashlib.sha256(p.read_bytes()).hexdigest()
                    for p in sorted(dest.rglob('*')) if p.is_file()}}
record['file_count'] = len(record['files'])
dest.with_suffix('.json').write_text(json.dumps(record, indent=2) + '\n')
print(json.dumps({'files': record['file_count'], 'observed_exited_pids': len(pids)}))
