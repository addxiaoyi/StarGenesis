import hashlib
import json
from pathlib import Path
import shutil
import tarfile
from run import ROOT, WORK

assert json.loads((WORK / 'sequence-state.json').read_text())['lifecycle'] == 'completed'
assert json.loads((WORK / 'runtime-sequence-command.json').read_text())['exit_code'] == 0
DEST = ROOT / 'docs/evidence/p11/personal-heap-gate-20261129'
DEST.mkdir()
sha = lambda raw: hashlib.sha256(raw).hexdigest()
previous = ROOT / 'docs/evidence/p11/codec-sharing-20261129'
hashes = json.loads((previous / 'candidate-source-hashes.json').read_text())
for name, digest in hashes.items(): assert sha((ROOT / name).read_bytes()) == digest, name
for source, target in [('candidate-source.tar.gz', 'production-source.tar.gz'),
                       ('candidate-source-hashes.json', 'production-source-hashes.json'),
                       ('java21-build.json', 'java21-build.json'), ('java21-reports.tar.gz', 'java21-reports.tar.gz')]:
    shutil.copyfile(previous / source, DEST / target)
binding = dict(production_unchanged=True, plugin_sha256=sha((WORK / 'frozen/plugin.jar').read_bytes()),
               source_commit=json.loads((WORK / 'plan.json').read_text())['baseline_commit'],
               build_evidence='../codec-sharing-20261129.json', prior_build_reused=True,
               note='No Java/source/resource/POM change; previous 1,484-test Java21 build bound to the exact frozen JAR.')
assert binding['plugin_sha256'] == json.loads((previous / 'java21-build.json').read_text())['plugin_sha256']
(DEST / 'source-binding.json').write_text(json.dumps(binding, indent=2) + '\n')
for path in WORK.iterdir():
    if (path.is_file() and path.suffix in ['.json', '.log', '.py', '.mjs', '.patch', '.png', '.svg']
            and not path.name.startswith(('archive-', 'portable-audit-'))):
        shutil.copyfile(path, DEST / path.name)
for folder in ['baseline-tools', 'load-scripts', 'reviewers']:
    shutil.copytree(WORK / folder, DEST / folder, ignore=shutil.ignore_patterns('__pycache__'))
inventory = {}
labels = [row[0] for row in json.loads((WORK / 'load-plan.json').read_text())['profiles']]
with tarfile.open(DEST / 'runtime.tar.gz', 'w:gz') as archive:
    for label in labels:
        directory = WORK / label
        files = {directory / name for name in ['benchmark-server.log', 'benchmark-gc.log', 'personal-transactions.jsonl',
                                              'server.properties', 'eula.txt', 'ops.json', 'plugins/StarGenesis/config.yml']}
        for child in ['personal-checkpoints', 'plugins/StarGenesis/player-state', 'config']:
            files.update(path for path in (directory / child).rglob('*') if path.is_file())
        for path in sorted(files):
            assert path.is_file() and not path.is_symlink()
            raw = path.read_bytes(); name = str(path.relative_to(WORK))
            inventory[name] = dict(bytes=len(raw), sha256=sha(raw)); archive.add(path, arcname=name)
        assert sha((directory / 'plugins/StarGenesis.jar').read_bytes()) == binding['plugin_sha256']
(DEST / 'runtime-files.json').write_text(json.dumps(inventory, indent=2) + '\n')
processes = []
for path in sorted(DEST.glob('*-command.json')):
    row = json.loads(path.read_text()); assert 'exit_code' in row and not Path('/proc', str(row['pid'])).exists(), path
    processes.append(dict(pid=row['pid'], exit_code=row['exit_code'], record=path.name, exited=True))
for label in labels:
    raw = json.loads((WORK / (label + '.json')).read_text())
    for key, pid in [('server', raw['server_process']['pid']), ('worker', raw['worker_pid'])]:
        assert not Path('/proc', str(pid)).exists()
        processes.append(dict(pid=pid, record=label + '.json', role=key, exited=True))
for kind in ['paper', 'folia']:
    raw = json.loads((WORK / (kind + '-restart.json')).read_text())
    for key in ['server_pid', 'worker_pid']:
        pid = raw[key]; assert not Path('/proc', str(pid)).exists()
        processes.append(dict(pid=pid, record=kind + '-restart.json', role=key, exited=True))
(DEST / 'processes.json').write_text(json.dumps(processes, indent=2) + '\n')
manifest = {str(p.relative_to(DEST)): sha(p.read_bytes()) for p in sorted(DEST.rglob('*')) if p.is_file()}
(DEST / 'manifest.json').write_text(json.dumps(manifest, indent=2) + '\n')
print(json.dumps(dict(files=len(manifest), runtime_files=len(inventory), processes=len(processes))))
