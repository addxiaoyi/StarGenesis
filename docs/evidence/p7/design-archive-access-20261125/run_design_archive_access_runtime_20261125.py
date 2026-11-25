from pathlib import Path
import subprocess,json,os,datetime,hashlib
root=Path('/home/add/stargenesis');state_path=root/'.work/design-archive-access-runtime-sequence-20261125.json'
assert not state_path.exists()
expected='8589df10c0b970e75ae089255ff3ef36926293d37961157daba9627538e7f5c6'
assert hashlib.sha256((root/'.work/design-archive-access-java21.jar').read_bytes()).hexdigest()==expected
frozen_files=['scripts/design_archive_smoke.mjs','scripts/design_exchange.mjs','scripts/server_benchmark.mjs','stargenesis-design/src/main/resources/examples/blueprint.json','stargenesis-paper/src/main/resources/config.yml']
frozen_hashes={name:hashlib.sha256((root/name).read_bytes()).hexdigest() for name in frozen_files}
state={'scope':'Shared host signed blueprint archive: first and duplicate import, permission and symlink faults, wrong path, corrupted package, trust revocation and recovery across two normal restarts. Console operations without players. Overlaps frozen protocol-task P11 queue; no real settlement, humans, power-loss or performance acceptance.','source_sha256':frozen_hashes,'plugin_sha256':expected,'lifecycle':'running','worker_pid':os.getpid(),'runs':[],'started_at':datetime.datetime.now(datetime.timezone.utc).isoformat()}
def save():
 temp=state_path.with_suffix('.tmp');temp.write_text(json.dumps(state,indent=2)+'\n');temp.replace(state_path)
save()
try:
 for kind,build in [('paper',132),('folia',14)]:
  assert all(hashlib.sha256((root/name).read_bytes()).hexdigest()==digest for name,digest in frozen_hashes.items())
  prefix=f'design-archive-access-runtime-{kind}-20261125';runtime=Path(f'/home/add/StarGenesis/.work/workshop-final-console-{kind}')
  command=['node','scripts/design_archive_smoke.mjs','--kind',kind,'--java','/usr/lib/jvm/java-21-openjdk-amd64/bin/java','--server-jar',f'/home/add/StarGenesis/.work/server-artifacts/{kind}-1.21.11-{build}.jar','--plugin-jar',str(root/'.work/design-archive-access-java21.jar'),'--runtime-directory',str(runtime),'--directory',str(root/'.work'/prefix),'--result',str(root/'.work'/f'{prefix}.json'),'--eula',str(runtime/'eula.txt')]
  record={'kind':kind,'command':command,'started_at':datetime.datetime.now(datetime.timezone.utc).isoformat()};state['runs'].append(record);save()
  with (root/'.work'/f'{prefix}-launch.log').open('x') as log:
   process=subprocess.Popen(command,cwd=root,stdin=subprocess.DEVNULL,stdout=log,stderr=subprocess.STDOUT);record['worker_pid']=process.pid;save();record['exit_code']=process.wait()
  result=json.loads((root/'.work'/f'{prefix}.json').read_text());record['passed']=result['passed'];record['finished_at']=datetime.datetime.now(datetime.timezone.utc).isoformat();record['checks']=len(result['checks']);save()
  assert record['exit_code']==0 and record['passed'],prefix
 state['lifecycle']='completed';state['passed']=True
except BaseException as failure:
 state['lifecycle']='failed';state['passed']=False;state['error']=repr(failure)
finally:
 state['finished_at']=datetime.datetime.now(datetime.timezone.utc).isoformat();save()
