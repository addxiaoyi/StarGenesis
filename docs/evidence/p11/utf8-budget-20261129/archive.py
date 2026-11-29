import hashlib
import json
from pathlib import Path
import shutil
import tarfile
from run import ROOT, WORK

DEST = ROOT / 'docs/evidence/p11/utf8-budget-20261129'
assert json.loads((WORK / 'runtime-state.json').read_text())['lifecycle'] == 'completed'
DEST.mkdir()
sha = lambda data: hashlib.sha256(data).hexdigest()
for name, digest in json.loads((WORK / 'source-hashes.json').read_text()).items():
    assert sha((ROOT / name).read_bytes()) == digest, name

def pack(source, destination):
    with tarfile.open(destination, 'w:gz') as archive:
        for path in sorted(source.rglob('*')):
            if path.is_file():
                assert not path.is_symlink()
                archive.add(path, arcname=str(path.relative_to(source)))

for path in WORK.iterdir():
    if (path.is_file() and path.suffix in ['.json', '.jsonl', '.py', '.log', '.java', '.patch', '.gz', '.txt', '.mjs']
            and not path.name.startswith(('archive-', 'portable-audit-'))):
        shutil.copyfile(path, DEST / path.name)
for folder in ['load-scripts', 'reviewers', 'first-utf8-probe']:
    shutil.copytree(WORK / folder, DEST / folder, ignore=shutil.ignore_patterns('__pycache__', '*.class'))
for folder in ['inputs', 'baseline-results', 'java21-results', 'java25-results', 'probe-classes']:
    pack(WORK / folder, DEST / (folder + '.tar.gz'))
for label in ['java21', 'java25']:
    for source, target in [('build.json', '-build.json'), ('reports.tar.gz', '-reports.tar.gz')]:
        shutil.copyfile(WORK / label / source, DEST / (label + target))
inventory = {}
with tarfile.open(DEST / 'runtime.tar.gz', 'w:gz') as archive:
    for label in ['paper-candidate', 'folia-candidate']:
        directory = WORK / label
        paths = {directory / name for name in ['benchmark-server.log', 'benchmark-gc.log', 'personal-transactions.jsonl',
            'server.properties', 'eula.txt', 'ops.json', 'plugins/StarGenesis/config.yml']}
        for child in ['personal-checkpoints', 'plugins/StarGenesis/player-state', 'config']:
            paths.update(path for path in (directory / child).rglob('*') if path.is_file())
        for path in sorted(paths):
            assert path.is_file() and not path.is_symlink()
            name = str(path.relative_to(WORK)); data = path.read_bytes()
            inventory[name] = dict(bytes=len(data), sha256=sha(data)); archive.add(path, arcname=name)
        assert sha((directory / 'plugins/StarGenesis.jar').read_bytes()) == json.loads((WORK / 'java21/build.json').read_text())['plugin_sha256']
(DEST / 'runtime-files.json').write_text(json.dumps(inventory, indent=2) + '\n')
processes = []
for path in sorted(DEST.glob('*-command.json')):
    row = json.loads(path.read_text()); assert 'exit_code' in row and not Path('/proc', str(row['pid'])).exists(), path
    processes.append(dict(pid=row['pid'], exit_code=row['exit_code'], record=path.name, exited=True))
for kind in ['paper', 'folia']:
    for suffix, keys in [('candidate', ['worker_pid']), ('restart', ['worker_pid', 'server_pid'])]:
        raw = json.loads((DEST / (kind + '-' + suffix + '.json')).read_text())
        pids = [raw[key] for key in keys]
        if suffix == 'candidate': pids.append(raw['server_process']['pid'])
        for pid in pids:
            assert not Path('/proc', str(pid)).exists()
            processes.append(dict(pid=pid, record=kind + '-' + suffix + '.json', exited=True))
(DEST / 'processes.json').write_text(json.dumps(processes, indent=2) + '\n')
manifest = {str(path.relative_to(DEST)):sha(path.read_bytes()) for path in sorted(DEST.rglob('*')) if path.is_file()}
(DEST / 'manifest.json').write_text(json.dumps(manifest, indent=2) + '\n')
print(json.dumps(dict(files=len(manifest), runtime_files=len(inventory), processes=len(processes))))
