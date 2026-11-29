import hashlib
import json
from pathlib import Path
import shutil
import tarfile
from run import ROOT, WORK

DEST = ROOT / 'docs/evidence/p11/codec-sharing-20261129'
DEST.mkdir()
sha = lambda raw: hashlib.sha256(raw).hexdigest()
for name, digest in json.loads((WORK / 'source-hashes.json').read_text()).items():
    assert sha((ROOT / name).read_bytes()) == digest, name

def pack(source, destination):
    with tarfile.open(destination, 'w:gz') as archive:
        for path in sorted(source.rglob('*')):
            if path.is_file():
                assert not path.is_symlink()
                archive.add(path, arcname=str(path.relative_to(source)))

for label, folder in [('baseline', 'baseline/source'), ('candidate', 'source')]:
    pack(WORK / folder, DEST / (label + '-source.tar.gz'))
    path = WORK / ('baseline/source-hashes.json' if label == 'baseline' else 'source-hashes.json')
    shutil.copyfile(path, DEST / (label + '-source-hashes.json'))
for name in ['inputs', 'baseline-results', 'java21-results', 'java25-results']:
    pack(WORK / name, DEST / (name + '.tar.gz'))
excluded = {'allocation-export.log', 'candidate-allocation-export.log', 'allocation-projection.json',
            'candidate-allocation-projection.json', 'source-hashes.json'}
for path in WORK.iterdir():
    if (path.is_file() and path.suffix in ['.json', '.py', '.log', '.java', '.patch', '.gz', '.txt', '.mjs']
            and path.name not in excluded and not path.name.startswith(('archive-', 'portable-audit-'))):
        shutil.copyfile(path, DEST / path.name)
for folder in ['load-scripts', 'reviewers']:
    shutil.copytree(WORK / folder, DEST / folder, ignore=shutil.ignore_patterns('__pycache__'))
for label in ['java21', 'java25']:
    for source, target in [('build.json', '-build.json'), ('reports.tar.gz', '-reports.tar.gz')]:
        shutil.copyfile(WORK / label / source, DEST / (label + target))
inventory = {}
labels = ['paper-profile', 'paper-candidate', 'folia-candidate']
with tarfile.open(DEST / 'runtime.tar.gz', 'w:gz') as archive:
    for label in labels:
        folder = WORK / label
        files = {folder / name for name in ['benchmark-server.log', 'benchmark-gc.log', 'personal-transactions.jsonl',
                                            'server.properties', 'eula.txt', 'ops.json', 'plugins/StarGenesis/config.yml']}
        for child in ['personal-checkpoints', 'plugins/StarGenesis/player-state', 'config']:
            files.update(path for path in (folder / child).rglob('*') if path.is_file())
        for path in sorted(files):
            assert path.is_file() and not path.is_symlink()
            name = str(path.relative_to(WORK)); raw = path.read_bytes()
            inventory[name] = dict(bytes=len(raw), sha256=sha(raw))
            archive.add(path, arcname=name)
        raw = json.loads((WORK / (label + '.json')).read_text())
        assert sha((folder / 'plugins/StarGenesis.jar').read_bytes()) == raw['plugin_jar_sha256']
(DEST / 'runtime-files.json').write_text(json.dumps(inventory, indent=2) + '\n')
processes = []
for path in sorted(DEST.glob('*-command.json')):
    info = json.loads(path.read_text()); assert 'exit_code' in info and not Path('/proc', str(info['pid'])).exists(), path
    processes.append(dict(pid=info['pid'], exit_code=info['exit_code'], record=path.name, exited=True))
for label in labels:
    raw = json.loads((WORK / (label + '.json')).read_text())
    for key, pid in [('server', raw['server_process']['pid']), ('worker', raw['worker_pid'])]:
        assert not Path('/proc', str(pid)).exists(), (label, pid)
        processes.append(dict(pid=pid, record=label + '.json', role=key, exited=True))
for label in ['paper', 'folia']:
    raw = json.loads((WORK / (label + '-restart.json')).read_text())
    for key in ['server_pid', 'worker_pid']:
        pid = raw[key]; assert not Path('/proc', str(pid)).exists()
        processes.append(dict(pid=pid, record=label + '-restart.json', role=key, exited=True))
(DEST / 'processes.json').write_text(json.dumps(processes, indent=2) + '\n')
manifest = {str(path.relative_to(DEST)): sha(path.read_bytes()) for path in sorted(DEST.rglob('*')) if path.is_file()}
(DEST / 'manifest.json').write_text(json.dumps(manifest, indent=2) + '\n')
print(json.dumps(dict(files=len(manifest), runtime_files=len(inventory), processes=len(processes))))
