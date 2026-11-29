import gzip,hashlib,json,re,shutil,subprocess
from pathlib import Path
from run import ROOT,WORK
sha=lambda p:hashlib.sha256(p.read_bytes()).hexdigest()
for name,digest in json.loads((WORK/'source-hashes.json').read_text()).items():assert sha(ROOT/name)==digest
DEST=ROOT/'docs/evidence/p4/protocol-request-binding-20261129';DEST.mkdir()
for p in WORK.iterdir():
 if p.is_file() and p.suffix in ['.json','.log','.java','.py','.patch','.gz','.xml','.txt']:
  if p.name.startswith('archive') and p.suffix in ['.json','.log']:continue
  if p.suffix=='.txt':(DEST/(p.name+'.gz')).write_bytes(gzip.compress(p.read_bytes(),mtime=0))
  else:shutil.copyfile(p,DEST/p.name)
for label in ['java21','java25']:
 for name in ['build.json','reports.tar.gz']:shutil.copyfile(WORK/label/name,DEST/(label+'-'+name))
for label in ['baseline','java21','java25']:shutil.copytree(WORK/(label+'-probe-records'),DEST/(label+'-probe-records'))
processes=[]
def collect_commands(source,target,prefix=''):
 for p in source.glob('*-command.json'):
  if p.name.startswith('archive'):continue
  row=json.loads(p.read_text());expected=1 if p.name=='baseline-regression-command.json' or prefix=='first-runtime/' else 0
  assert row['exit_code']==expected and not Path('/proc',str(row['pid'])).exists(),p
  processes.append(dict(record=prefix+p.name,pid=row['pid'],exit_code=row['exit_code'],exited=True))
def capture_runtime(base,dest,label,prefix=''):
 source=base/(label+'-runtime');target=dest/(label+'-runtime');target.mkdir()
 result=json.loads((base/(label+'-runtime.json')).read_text())
 for server in result['servers'].values():shutil.copyfile(source/server['log_file'],target/server['log_file'])
 for p in source.rglob('*.state'):
  out=target/p.relative_to(source);out.parent.mkdir(parents=True,exist_ok=True);shutil.copyfile(p,out)
 for backend in ['hub_a','hub_b']:
  assert 'allow-real-settlement: false' in (source/backend/'plugins/StarGenesis/config.yml').read_text()
  assert not list((source/backend/'plugins/StarGenesis/protocol-relay/outbox').glob('*.bin'))
 for stage in ['compile','archive']:
  f=result['protocol_player_fixture'];pid=f[stage+'_pid'];assert f[stage+'_exit']==0 and not Path('/proc',str(pid)).exists()
  processes.append(dict(record=prefix+label+'/player-fixture-'+stage,pid=pid,exit_code=0,exited=True))
 for name,row in result['servers'].items():
  assert row['exit_code']==0 and row['signal'] is None and not Path('/proc',str(row['pid'])).exists()
  processes.append(dict(record=prefix+label+'/'+name,pid=row['pid'],exit_code=0,exited=True))
for label in ['paper','folia']:capture_runtime(WORK,DEST,label)
first=DEST/'first-runtime';first.mkdir()
for p in (WORK/'first-runtime').iterdir():
 if p.is_file():shutil.copyfile(p,first/p.name)
for label in ['paper','folia']:capture_runtime(WORK/'first-runtime',first,label,'first-runtime/')
collect_commands(WORK,DEST);collect_commands(WORK/'first-runtime',first,'first-runtime/')
scripts=set()
def capture_script(name):
 if name in scripts:return
 scripts.add(name);source=ROOT/'scripts'/name;target=DEST/'runtime-scripts'/name
 target.parent.mkdir(parents=True,exist_ok=True);shutil.copyfile(source,target)
 for dependency in re.findall(r"from ['\"]\./([^'\"]+\.mjs)['\"]",source.read_text()):capture_script(dependency)
capture_script('protocol_proxy_smoke.mjs');capture_script('protocol_inbox_interactions_smoke.mjs')
for folder,names in [('protocol-player-worker',['ProtocolPlayerFixture.java','plugin.yml']),('arena-input',['ArenaInputFixture.java','plugin.yml'])]:
 for name in names:
  target=DEST/'runtime-scripts/fixtures'/folder/name;target.parent.mkdir(parents=True,exist_ok=True)
  shutil.copyfile(ROOT/'scripts/fixtures'/folder/name,target)
for name in ['docs/PROTOCOL_ENGINE.md','.github/workflows/verify.yml']:
 target=DEST/'current'/name;target.parent.mkdir(parents=True,exist_ok=True);shutil.copyfile(ROOT/name,target)
(DEST/'changes.patch').write_bytes(subprocess.check_output(['git','diff','--','stargenesis-paper','scripts','.github/workflows/verify.yml','docs/PROTOCOL_ENGINE.md'],cwd=ROOT))
(DEST/'processes.json').write_text(json.dumps(processes,indent=2)+'\n')
manifest={str(p.relative_to(DEST)):sha(p) for p in sorted(DEST.rglob('*')) if p.is_file()}
(DEST/'manifest.json').write_text(json.dumps(manifest,indent=2)+'\n')
print(json.dumps(dict(files=len(manifest),processes=len(processes),directory=str(DEST))))
