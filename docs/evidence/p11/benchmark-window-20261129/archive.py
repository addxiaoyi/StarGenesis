import hashlib,json,shutil,subprocess,tarfile
from pathlib import Path
from run import ROOT,WORK

sha=lambda data:hashlib.sha256(data).hexdigest()
assert json.loads((WORK/'runtime-sequence-command.json').read_text())['exit_code']==0
assert json.loads((WORK/'runtime-state.json').read_text())['lifecycle']=='completed'
frozen=json.loads((WORK/'script-hashes.json').read_text())
assert all(sha((ROOT/'scripts'/name).read_bytes())==digest for name,digest in frozen.items())
previous=ROOT/'.work/ecology-digest-buffer-20261129'
java_sources=json.loads((previous/'source-hashes.json').read_text())
assert all(sha((ROOT/name).read_bytes())==digest for name,digest in java_sources.items())
plugin=ROOT/'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar'
assert sha(plugin.read_bytes())==sha((WORK/'plugin.jar').read_bytes())==json.loads((WORK/'plan.json').read_text())['plugin_sha256']
(WORK/'source-binding.json').write_text(json.dumps(dict(java_source_unchanged=True,java_source_files=len(java_sources),
 java_source_inventory_sha256=sha((previous/'source-hashes.json').read_bytes()),plugin_unchanged=True,plugin_sha256=sha(plugin.read_bytes()),
 previous_build_evidence='docs/evidence/p5/ecology-digest-buffer-20261129',java_not_rebuilt=True),indent=2)+'\n')
dest=ROOT/'docs/evidence/p11/benchmark-window-20261129';dest.mkdir()
for p in WORK.iterdir():
 if p.is_file() and p.name not in ['plugin.jar','archive.log'] and not p.name.startswith(('archive-', 'portable-audit-')):shutil.copyfile(p,dest/p.name)
for name in ['baseline-tools','tools','reviewers','history']:shutil.copytree(WORK/name,dest/name,ignore=shutil.ignore_patterns('__pycache__'))
runtime=[]
for label in ['paper-personal','folia-personal']:
 directory=WORK/label
 for name in ['benchmark-server.log','benchmark-gc.log','personal-transactions.jsonl','server.properties','ops.json','plugins/StarGenesis/config.yml']:runtime.append(directory/name)
 for name in ['personal-checkpoints','plugins/StarGenesis/player-state','config']:runtime.extend(p for p in (directory/name).rglob('*') if p.is_file())
inventory={}
with tarfile.open(dest/'runtime.tar.gz','w:gz') as tar:
 for p in sorted(runtime):
  assert p.is_file() and not p.is_symlink();name=str(p.relative_to(WORK));data=p.read_bytes()
  assert name not in inventory;inventory[name]=dict(bytes=len(data),sha256=sha(data));tar.add(p,arcname=name)
(dest/'runtime-files.json').write_text(json.dumps(inventory,indent=2)+'\n')
processes=[]
for p in sorted(WORK.glob('*-command.json')):
 if p.name.startswith(('archive-','portable-audit-')):continue
 row=json.loads(p.read_text());assert 'exit_code' in row and not Path('/proc',str(row['pid'])).exists()
 processes.append(dict(pid=row['pid'],record=p.name,exit_code=row['exit_code'],exited=True))
for label in ['paper-personal','folia-personal']:
 raw=json.loads((WORK/(label+'.json')).read_text());pid=raw['server_process']['pid'];assert raw['server_exit']['code']==0 and not Path('/proc',str(pid)).exists()
 processes.append(dict(pid=pid,record=label+'.json/server',exit_code=0,exited=True))
(dest/'processes.json').write_text(json.dumps(processes,indent=2)+'\n')
manifest={str(p.relative_to(dest)):sha(p.read_bytes()) for p in sorted(dest.rglob('*')) if p.is_file()}
(dest/'manifest.json').write_text(json.dumps(manifest,indent=2)+'\n')
summary=dict(files=len(manifest),runtime_files=len(inventory),recorded_processes_exited=len(processes),manifest_sha256=sha((dest/'manifest.json').read_bytes()),
 directory=str(dest.relative_to(ROOT)),plugin_sha256=sha(plugin.read_bytes()),scope='Exact workload-end capture and audit, historical outcome preservation; no Java plugin or numerical threshold change.')
dest.with_suffix('.json').write_text(json.dumps(summary,indent=2)+'\n');print(json.dumps(summary),flush=True)
