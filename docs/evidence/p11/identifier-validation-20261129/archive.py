import hashlib,json,shutil,tarfile
from pathlib import Path
from run import ROOT,WORK
sha=lambda b:hashlib.sha256(b).hexdigest()
assert json.loads((WORK/'continuation-command.json').read_text())['exit_code']==0
assert json.loads((WORK/'runtime-state.json').read_text())['lifecycle']=='completed'
frozen=json.loads((WORK/'source-hashes.json').read_text());assert all(sha((ROOT/name).read_bytes())==value for name,value in frozen.items())
assert sha((ROOT/'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar').read_bytes())==sha((WORK/'java21/plugin.jar').read_bytes())
dest=ROOT/'docs/evidence/p11/identifier-validation-20261129';dest.mkdir()
for p in WORK.iterdir():
 if p.is_file() and p.suffix!='.jar' and not p.name.startswith(('archive-','portable-')) and p.name!='archive.log':shutil.copyfile(p,dest/p.name)
for name in ['tools','reviewers','baseline-source','probe-classes']:shutil.copytree(WORK/name,dest/name,ignore=shutil.ignore_patterns('__pycache__'))
for label in ['java21','java25']:
 (dest/label).mkdir()
 for name in ['build.json','reports.tar.gz']:shutil.copyfile(WORK/label/name,dest/label/name)
with tarfile.open(dest/'compatibility.tar.gz','w:gz') as tar:
 for name in ['inputs','baseline-documents','java21-documents','java25-documents']:tar.add(WORK/name,arcname=name)
inventory={};paths=[]
for label in ['paper-personal','folia-personal']:
 directory=WORK/label
 paths += [directory/name for name in ['benchmark-server.log','benchmark-gc.log','personal-transactions.jsonl','server.properties','ops.json','plugins/StarGenesis/config.yml']]
 for name in ['personal-checkpoints','plugins/StarGenesis/player-state','config']:paths+=sorted(p for p in (directory/name).rglob('*') if p.is_file())
with tarfile.open(dest/'runtime.tar.gz','w:gz') as tar:
 for p in sorted(paths):
  assert not p.is_symlink();name=str(p.relative_to(WORK));data=p.read_bytes();inventory[name]=dict(bytes=len(data),sha256=sha(data));tar.add(p,arcname=name)
(dest/'runtime-files.json').write_text(json.dumps(inventory,indent=2)+'\n')
processes=[]
for p in sorted(WORK.glob('*-command.json')):
 if p.name.startswith(('archive-','portable-')):continue
 row=json.loads(p.read_text());assert 'exit_code' in row and not Path('/proc',str(row['pid'])).exists()
 processes.append(dict(pid=row['pid'],record=p.name,exit_code=row['exit_code'],exited=True))
for label in ['paper-personal','folia-personal']:
 raw=json.loads((WORK/(label+'.json')).read_text());pid=raw['server_process']['pid'];assert raw['server_exit']['code']==0 and not Path('/proc',str(pid)).exists()
 processes.append(dict(pid=pid,record=label+'.json/server',exit_code=0,exited=True))
(dest/'processes.json').write_text(json.dumps(processes,indent=2)+'\n')
manifest={str(p.relative_to(dest)):sha(p.read_bytes()) for p in sorted(dest.rglob('*')) if p.is_file()}
(dest/'manifest.json').write_text(json.dumps(manifest,indent=2)+'\n')
report=dict(directory=str(dest.relative_to(ROOT)),files=len(manifest),runtime_files=len(inventory),source_files=len(frozen),manifest_sha256=sha((dest/'manifest.json').read_bytes()),plugin_sha256=sha((WORK/'java21/plugin.jar').read_bytes()),scope='Unchanged ASCII identifier/token contracts with lower allocation; full builds, artifact compatibility and live regression. Shared host; external acceptance and default heap gate remain open.')
dest.with_suffix('.json').write_text(json.dumps(report,indent=2)+'\n');print(json.dumps(report))
