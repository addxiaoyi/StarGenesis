import hashlib, json, os, shutil, tarfile, zipfile
from pathlib import Path
from run import ROOT, WORK

DEST = ROOT / 'docs/evidence/p11/player-state-allocation-20261129'
DEST.mkdir()

def sha(path): return hashlib.sha256(path.read_bytes()).hexdigest()

for name, digest in json.loads((WORK / 'source-hashes.json').read_text()).items():
    assert sha(ROOT / name) == digest, name
for name in ['PlayerStateAllocationProbe.java', 'PlayerStateEnduranceProbe.java', 'PlayerStateDurabilityProbe.java']:
    assert (WORK / name).read_bytes() == (ROOT / 'scripts/fixtures' / name).read_bytes()
assert (WORK / 'player_state_durability_faults.py').read_bytes() == (ROOT / 'scripts/player_state_durability_faults.py').read_bytes()

for name in ['inputs', 'baseline-results', 'java21-results', 'java25-results', 'java21-faults', 'java25-faults',
             'java21-endurance', 'java25-endurance', 'validation-initial']:
    with tarfile.open(DEST / (name + '.tar.gz'), 'w:gz') as archive:
        for path in sorted((WORK / name).rglob('*')):
            if path.is_file() and path.suffix not in ['.class', '.jar']:
                archive.add(path, arcname=str(path.relative_to(WORK / name)))

for path in WORK.iterdir():
    if path.is_file() and path.suffix in ['.json', '.log', '.py', '.java', '.patch', '.gz', '.txt']:
        if path.name in ['profile-export.log', 'archive-command.json', 'archive.log']: continue
        shutil.copyfile(path, DEST / path.name)

artifacts = {}
for label, jar in [('baseline', WORK / 'baseline/plugin.jar'), ('baseline-java25', WORK / 'baseline/plugin-java25.jar'),
                    ('java21', WORK / 'java21/plugin.jar'), ('java25', WORK / 'java25/plugin.jar')]:
    with zipfile.ZipFile(jar) as archive:
        entries = {name: hashlib.sha256(archive.read(name)).hexdigest() for name in sorted(archive.namelist()) if not name.endswith('/')}
    artifacts[label] = {'sha256': sha(jar), 'bytes': jar.stat().st_size, 'entries': entries}
    if label in ['java21', 'java25']:
        shutil.copyfile(WORK / label / 'build.json', DEST / (label + '-build.json'))
        shutil.copyfile(WORK / label / 'reports.tar.gz', DEST / (label + '-reports.tar.gz'))
(DEST / 'artifacts.json').write_text(json.dumps(artifacts, indent=2) + '\n')

processes = []
def process(pid, code, **extra):
    try: os.kill(pid, 0); alive = True
    except ProcessLookupError: alive = False
    assert not alive, (pid, extra)
    processes.append({'pid': pid, 'exit_code': code, 'exited': True, **extra})
for path in sorted(DEST.glob('*-command.json')):
    record = json.loads(path.read_text()); assert 'exit_code' in record, path
    process(record['pid'], record['exit_code'], record=path.name)
for label in ['java21', 'java25']:
    result = json.loads((WORK / (label + '-faults/result.json')).read_text())
    for index, command in enumerate(result['commands']):
        process(command['pid'], command['returncode'], native_case=label, command_index=index)
(DEST / 'processes.json').write_text(json.dumps(processes, indent=2) + '\n')

manifest = {str(path.relative_to(DEST)): sha(path) for path in sorted(DEST.rglob('*')) if path.is_file()}
(DEST / 'manifest.json').write_text(json.dumps(manifest, indent=2) + '\n')
print(json.dumps({'payload_files': len(manifest), 'processes': len(processes), 'artifacts': {key: value['sha256'] for key, value in artifacts.items()}}, indent=2))
