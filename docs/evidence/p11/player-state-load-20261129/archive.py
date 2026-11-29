import hashlib
import json
import shutil
import subprocess
import tarfile
from pathlib import Path
from run import ROOT, WORK

sha = lambda value: hashlib.sha256(value).hexdigest()
assert json.loads((WORK/'continuation-command.json').read_text())['exit_code'] == 0
assert json.loads((WORK/'runtime-state.json').read_text())['lifecycle'] == 'completed'
frozen = json.loads((WORK/'source-hashes.json').read_text())
assert all(sha((ROOT/name).read_bytes()) == digest for name, digest in frozen.items())
assert sha((ROOT/'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar').read_bytes()) == sha((WORK/'java21/plugin.jar').read_bytes())
dest = ROOT/'docs/evidence/p11/player-state-load-20261129'; dest.mkdir()
for path in WORK.iterdir():
    if path.is_file() and path.suffix != '.jar' and not path.name.startswith(('archive-','portable-')) and path.name != 'archive.log':
        shutil.copyfile(path,dest/path.name)
for name in ['tools','reviewers','baseline-contract']:
    shutil.copytree(WORK/name,dest/name,ignore=shutil.ignore_patterns('__pycache__'))
shutil.copyfile(ROOT/'scripts/fixtures/PlayerStateLoadProbe.java',dest/'PlayerStateLoadProbe.java')
for label in ['java21','java25']:
    (dest/label).mkdir()
    for name in ['build.json','reports.tar.gz']: shutil.copyfile(WORK/label/name,dest/label/name)
with tarfile.open(dest/'compatibility.tar.gz','w:gz') as archive:
    for label in ['baseline','java21','java25']: archive.add(WORK/(label+'-verify'),arcname=label+'-verify')
runtime = {}; paths = []
for label in ['paper-personal','folia-personal']:
    directory = WORK/label
    paths += [directory/name for name in ['benchmark-server.log','benchmark-gc.log','personal-transactions.jsonl','server.properties','ops.json','plugins/StarGenesis/config.yml']]
    for name in ['personal-checkpoints','plugins/StarGenesis/player-state','config']:
        paths += sorted(path for path in (directory/name).rglob('*') if path.is_file())
with tarfile.open(dest/'runtime.tar.gz','w:gz') as archive:
    for path in sorted(paths):
        assert not path.is_symlink(); name = str(path.relative_to(WORK)); value = path.read_bytes()
        runtime[name] = dict(bytes=len(value),sha256=sha(value)); archive.add(path,arcname=name)
(dest/'runtime-files.json').write_text(json.dumps(runtime,indent=2)+'\n')
tools = {str(path.relative_to(dest)):sha(path.read_bytes()) for folder in ['tools','reviewers']
         for path in (dest/folder).rglob('*') if path.is_file()}
tools['PlayerStateLoadProbe.java'] = sha((dest/'PlayerStateLoadProbe.java').read_bytes())
(dest/'tool-hashes.json').write_text(json.dumps(tools,indent=2)+'\n')
processes = []
for path in sorted(WORK.glob('*-command.json')):
    if path.name.startswith(('archive-','portable-')): continue
    row = json.loads(path.read_text()); assert 'exit_code' in row and not Path('/proc',str(row['pid'])).exists()
    processes.append(dict(pid=row['pid'],record=path.name,exit_code=row['exit_code'],exited=True))
for label in ['paper-personal','folia-personal']:
    result = json.loads((WORK/(label+'.json')).read_text()); pid = result['server_process']['pid']
    assert result['server_exit']['code'] == 0 and not Path('/proc',str(pid)).exists()
    processes.append(dict(pid=pid,record=label+'.json/server',exit_code=0,exited=True))
(dest/'processes.json').write_text(json.dumps(processes,indent=2)+'\n')
(dest/'implementation.patch').write_bytes(subprocess.check_output(['git','diff','--binary','--','stargenesis-paper/src/main/java/dev/stargenesis/paper/PlayerStateStore.java','stargenesis-paper/src/test/java/dev/stargenesis/paper/PlayerStateStoreTest.java'],cwd=ROOT))
manifest = {str(path.relative_to(dest)):sha(path.read_bytes()) for path in sorted(dest.rglob('*')) if path.is_file()}
(dest/'manifest.json').write_text(json.dumps(manifest,indent=2)+'\n')
report = dict(directory=str(dest.relative_to(ROOT)),files=len(manifest),runtime_files=len(runtime),source_files=len(frozen),
    manifest_sha256=sha((dest/'manifest.json').read_bytes()),artifacts=json.loads((dest/'artifacts.json').read_text()),
    compatibility=json.loads((dest/'file-review.log').read_text()),
    measurements=json.loads((dest/'measurements-summary.json').read_text()),
    runtime=json.loads((dest/'runtime-summary.json').read_text()),
    scope='Lower allocation in PlayerStateStore authoritative reads; same file bytes, exact field rejection and migration/failure behavior. Actual filesystem microbenchmarks and short six-domain live regression; default heap and external acceptance remain open.')
dest.with_suffix('.json').write_text(json.dumps(report,indent=2)+'\n'); print(json.dumps(report,indent=2))
