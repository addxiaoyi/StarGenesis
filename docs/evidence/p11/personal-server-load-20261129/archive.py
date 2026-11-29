import hashlib
import json
import os
from pathlib import Path
import shutil
import tarfile
import zipfile

from run import ROOT, WORK

DEST = ROOT / 'docs/evidence/p11/personal-server-load-20261129'
assert json.loads((WORK / 'sequence-state.json').read_text())['lifecycle'] == 'completed'
assert json.loads((WORK / 'recovery-sequence-v2-command.json').read_text())['exit_code'] == 0
DEST.mkdir()
sha = lambda raw: hashlib.sha256(raw).hexdigest()

for path in WORK.iterdir():
    if path.is_file() and path.suffix in ['.json', '.log', '.py', '.mjs', '.gz', '.png', '.svg']:
        if path.name.startswith('archive-') or path.name.startswith('portable-audit-'):
            continue
        shutil.copy2(path, DEST / path.name)
for folder in ['load-scripts', 'pilot01-scripts', 'pilot02-scripts', 'pilot03-scripts', 'reviewers']:
    shutil.copytree(WORK / folder, DEST / folder, ignore=shutil.ignore_patterns('__pycache__'))

previous = ROOT / '.work/player-state-allocation-20261129'
source_hashes = json.loads((previous / 'source-hashes.json').read_text())
for name, digest in source_hashes.items():
    assert sha((ROOT / name).read_bytes()) == digest, name
for name in ['source-hashes.json', 'source.tar.gz']:
    shutil.copy2(previous / name, DEST / name)
current = DEST / 'source-tools'
current.mkdir()
for name in ['.github/workflows/verify.yml', '.github/workflows/release.yml',
             'scripts/personal_storage_benchmark.mjs', 'scripts/personal_storage_benchmark.test.mjs',
             'scripts/server_benchmark.mjs', 'scripts/audit_benchmark_evidence.py',
             'scripts/test_audit_benchmark_evidence.py']:
    path = current / name; path.parent.mkdir(parents=True, exist_ok=True); shutil.copy2(ROOT / name, path)

labels = ['pilot01-paper', 'pilot02-paper', 'pilot03-paper', 'paper-default', 'folia-default']
inventory = {}
with tarfile.open(DEST / 'runtime.tar.gz', 'w:gz') as archive:
    for label in labels:
        folder = WORK / label
        files = {folder / name for name in ['benchmark-server.log', 'benchmark-gc.log', 'personal-transactions.jsonl',
                                           'server.properties', 'eula.txt', 'ops.json']}
        for child in ['personal-checkpoints', 'plugins/StarGenesis/player-state', 'config']:
            files.update(p for p in (folder / child).rglob('*') if p.is_file())
        files.add(folder / 'plugins/StarGenesis/config.yml')
        for path in sorted(files):
            assert path.is_file() and not path.is_symlink(), path
            name = str(path.relative_to(WORK)); raw = path.read_bytes()
            inventory[name] = dict(bytes=len(raw), sha256=sha(raw))
            archive.add(path, arcname=name)
(DEST / 'runtime-files.json').write_text(json.dumps(inventory, indent=2) + '\n')

jar = WORK / 'frozen/plugin.jar'
with zipfile.ZipFile(jar) as archive:
    entries = {name: sha(archive.read(name)) for name in sorted(archive.namelist()) if not name.endswith('/')}
artifact = dict(sha256=sha(jar.read_bytes()), bytes=jar.stat().st_size, entries=entries,
                build_evidence='../player-state-allocation-20261129.json',
                source_commit='45e9c0771b61f5e8fe73db045fe2d76d8d23caae')
for label in labels:
    assert sha((WORK / label / 'plugins/StarGenesis.jar').read_bytes()) == artifact['sha256']
(DEST / 'artifact.json').write_text(json.dumps(artifact, indent=2) + '\n')

processes = []
for path in sorted(DEST.glob('*-command.json')):
    record = json.loads(path.read_text())
    assert 'exit_code' in record, path
    assert not Path('/proc', str(record['pid'])).exists(), record
    processes.append(dict(pid=record['pid'], exit_code=record['exit_code'], record=path.name, exited=True))
for label in labels:
    result = json.loads((WORK / (label + '.json')).read_text())
    assert not Path('/proc', str(result['server_process']['pid'])).exists(), label
    processes.append(dict(pid=result['server_process']['pid'], exit_code=result['server_exit']['code'], label=label, exited=True))
for kind in ['paper', 'folia']:
    result = json.loads((WORK / (kind + '-restart.json')).read_text())
    assert not Path('/proc', str(result['server_pid'])).exists(), kind
    processes.append(dict(pid=result['server_pid'], exit_code=result['server_exit']['code'], label=kind + '-restart', exited=True))
state = json.loads((WORK / 'sequence-state.json').read_text())
assert not Path('/proc', str(state['pid'])).exists()
(DEST / 'processes.json').write_text(json.dumps(processes, indent=2) + '\n')

manifest = {str(path.relative_to(DEST)): dict(bytes=path.stat().st_size, sha256=sha(path.read_bytes()))
            for path in sorted(DEST.rglob('*')) if path.is_file()}
(DEST / 'manifest.json').write_text(json.dumps(manifest, indent=2) + '\n')
print(json.dumps(dict(files=len(manifest), runtime_files=len(inventory), processes=len(processes), artifact=artifact['sha256'])))
