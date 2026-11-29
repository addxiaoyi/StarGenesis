import hashlib,json,shutil,tarfile
from pathlib import Path
from run import ROOT,WORK
sha=lambda raw:hashlib.sha256(raw).hexdigest()
DEST=ROOT/'docs/evidence/p11/design-canonical-stream-20261129'
assert json.loads((WORK/'continuation-command.json').read_text())['exit_code']==0
assert json.loads((WORK/'runtime-state.json').read_text())['lifecycle']=='completed'
assert all(sha((ROOT/name).read_bytes())==digest for name,digest in json.loads((WORK/'source-hashes.json').read_text()).items())
DEST.mkdir()
# The raw JFR and full JFR export stay private. Publish only allocation weights/classes/stacks.
excluded={'baseline.jar','baseline.jfr','allocation-export.log','baseline-allocation-export.json.gz'}
for path in WORK.iterdir():
 if path.is_file() and path.name not in excluded and not path.name.startswith(('archive-','portable-audit-')):
  shutil.copyfile(path,DEST/path.name)
for folder in ['load-scripts','reviewers']:
 shutil.copytree(WORK/folder,DEST/folder,ignore=shutil.ignore_patterns('__pycache__'))
for label in ['java21','java25']:
 for name in ['build.json','reports.tar.gz']:shutil.copyfile(WORK/label/name,DEST/(label+'-'+name))
def pack(filename,files):
 inventory={}
 with tarfile.open(DEST/filename,'w:gz') as archive:
  for path in sorted(files):
   assert path.is_file() and not path.is_symlink();name=str(path.relative_to(WORK));raw=path.read_bytes()
   assert name not in inventory;inventory[name]=dict(bytes=len(raw),sha256=sha(raw));archive.add(path,arcname=name)
 (DEST/(filename.removesuffix('.tar.gz')+'-files.json')).write_text(json.dumps(inventory,indent=2)+'\n')
 return inventory
compatibility=[]
for folder in ['inputs','baseline-results','java21-results','java25-results','first-preparation','second-preparation','probe-classes']:
 compatibility.extend(p for p in (WORK/folder).rglob('*') if p.is_file())
compatibility_inventory=pack('compatibility.tar.gz',compatibility)
runtime=[]
for label in ['baseline-profile','paper-personal','folia-personal']:
 directory=WORK/label
 for name in ['benchmark-server.log','benchmark-gc.log','personal-transactions.jsonl','server.properties','ops.json','plugins/StarGenesis/config.yml']:
  runtime.append(directory/name)
 for folder in ['personal-checkpoints','plugins/StarGenesis/player-state','config']:
  runtime.extend(p for p in (directory/folder).rglob('*') if p.is_file())
runtime_inventory=pack('runtime.tar.gz',runtime)
processes=[]
def process(pid,record,code):
 assert not Path('/proc',str(pid)).exists(),(record,pid)
 processes.append(dict(pid=pid,record=record,exit_code=code,exited=True))
for path in sorted(WORK.glob('*-command.json')):
 if path.name.startswith(('archive-','portable-audit-')):continue
 row=json.loads(path.read_text());process(row['pid'],path.name,row['exit_code'])
for label in ['baseline-profile','paper-personal','folia-personal']:
 raw=json.loads((WORK/(label+'.json')).read_text());process(raw['server_process']['pid'],label+'.json/server',raw['server_exit']['code'])
row=json.loads((WORK/'baseline-profile-runner.json').read_text());process(row['pid'],'baseline-profile-runner.json',row['exit_code'])
(DEST/'processes.json').write_text(json.dumps(processes,indent=2)+'\n')
manifest={str(p.relative_to(DEST)):sha(p.read_bytes()) for p in sorted(DEST.rglob('*')) if p.is_file()}
(DEST/'manifest.json').write_text(json.dumps(manifest,indent=2)+'\n')
summary=dict(files=len(manifest),compatibility_files=len(compatibility_inventory),runtime_files=len(runtime_inventory),processes_exited=len(processes),manifest_sha256=sha((DEST/'manifest.json').read_bytes()),directory=str(DEST.relative_to(ROOT)),artifacts={k:v['sha256'] for k,v in json.loads((WORK/'artifacts.json').read_text()).items()},scope='Canonical codec allocation and compatibility; default short runtime observations preserved. No full-server speed, default long-run heap, human/hardware, P9 or release acceptance.')
(DEST.with_suffix('.json')).write_text(json.dumps(summary,indent=2)+'\n');print(json.dumps(summary),flush=True)
