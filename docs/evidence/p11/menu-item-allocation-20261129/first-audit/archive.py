import hashlib
import json
from pathlib import Path
import shutil
import tarfile
from run import ROOT, WORK

DEST = ROOT / 'docs/evidence/p11/menu-item-allocation-20261129'
assert json.loads((WORK / 'runtime-sequence-command.json').read_text())['exit_code'] == 0
assert json.loads((WORK / 'runtime-state.json').read_text())['lifecycle'] == 'completed'
sha = lambda raw: hashlib.sha256(raw).hexdigest()
assert all(sha((ROOT / name).read_bytes()) == digest for name, digest in json.loads((WORK / 'source-hashes.json').read_text()).items())
DEST.mkdir()
for path in WORK.iterdir():
    if path.is_file() and not path.name.startswith(('archive-', 'portable-audit-')):
        shutil.copyfile(path, DEST / path.name)
for folder in ['fixture', 'prototype-fixture', 'load-scripts', 'reviewers']:
    shutil.copytree(WORK / folder, DEST / folder, ignore=shutil.ignore_patterns('__pycache__'))
for label in ['java21', 'java25']:
    shutil.copyfile(WORK / label / 'build.json', DEST / (label + '-build.json'))
    shutil.copyfile(WORK / label / 'reports.tar.gz', DEST / (label + '-reports.tar.gz'))

inventory = {}
def add(archive, path):
    assert path.is_file() and not path.is_symlink()
    name = str(path.relative_to(WORK)); raw = path.read_bytes()
    assert name not in inventory
    inventory[name] = dict(bytes=len(raw), sha256=sha(raw)); archive.add(path, arcname=name)
with tarfile.open(DEST / 'runtime.tar.gz', 'w:gz') as archive:
    for label in ['prototype', 'paper-items', 'folia-items']:
        directory = WORK / label
        for name in ['server.log', 'server.properties', 'compile-fixture.log', 'archive-fixture.log', 'plugins/StarGenesis/config.yml']:
            add(archive, directory / name)
        for path in sorted((directory / 'plugins/SgMenuItemFixture').rglob('*')):
            if path.is_file(): add(archive, path)
    for label in ['paper-personal', 'folia-personal']:
        directory = WORK / label
        for name in ['benchmark-server.log', 'benchmark-gc.log', 'personal-transactions.jsonl', 'server.properties', 'ops.json', 'plugins/StarGenesis/config.yml']:
            add(archive, directory / name)
        for folder in ['personal-checkpoints', 'plugins/StarGenesis/player-state', 'config']:
            for path in sorted((directory / folder).rglob('*')):
                if path.is_file(): add(archive, path)
(DEST / 'runtime-files.json').write_text(json.dumps(inventory, indent=2) + '\n')
processes = []
def process(pid, record, code):
    assert not Path('/proc', str(pid)).exists(), (record, pid)
    processes.append(dict(pid=pid, record=record, exit_code=code, exited=True))
for path in sorted(DEST.glob('*-command.json')):
    row = json.loads(path.read_text()); process(row['pid'], path.name, row['exit_code'])
for label in ['prototype', 'paper-items', 'folia-items']:
    for row in json.loads((DEST / (label + '.json')).read_text())['processes']:
        process(row['pid'], label + '.json/' + row['label'], row['exit_code'])
for kind in ['paper', 'folia']:
    raw = json.loads((DEST / (kind + '-personal.json')).read_text())
    process(raw['worker_pid'], kind + '-personal.json/worker', 0)
    process(raw['server_process']['pid'], kind + '-personal.json/server', raw['server_exit']['code'])
(DEST / 'processes.json').write_text(json.dumps(processes, indent=2) + '\n')
manifest = {str(p.relative_to(DEST)): sha(p.read_bytes()) for p in sorted(DEST.rglob('*')) if p.is_file()}
(DEST / 'manifest.json').write_text(json.dumps(manifest, indent=2) + '\n')
print(json.dumps(dict(files=len(manifest), runtime_files=len(inventory), processes=len(processes))))
