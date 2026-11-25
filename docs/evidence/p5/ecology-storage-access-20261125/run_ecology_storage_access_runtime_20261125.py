from pathlib import Path
import subprocess,json,os,datetime,hashlib
root=Path('/home/add/stargenesis');state_path=root/'.work/ecology-storage-access-runtime-sequence-20261125.json'
assert not state_path.exists()
expected='9c44668a6dc4eb75047a819ff66e41263772cf49b4eca4b09a13ef0cac459543'
assert hashlib.sha256((root/'.work/ecology-storage-access-java21.jar').read_bytes()).hexdigest()==expected
frozen_files=['scripts/shared_ecology_recovery_smoke.mjs','scripts/server_benchmark.mjs','scripts/protocol_proxy_smoke_helpers.mjs','scripts/fixtures/arena-input/ArenaInputFixture.java','scripts/fixtures/arena-input/plugin.yml','stargenesis-paper/src/main/resources/config.yml']
frozen_hashes={name:hashlib.sha256((root/name).read_bytes()).hexdigest() for name in frozen_files}
state={'scope':'Shared host ecology storage: live linked directory/record faults preserve original checkpoint and cached state; permission and link faults reject startup; repairs restore exact bytes. Includes command/menu input admission, 180 seconds of denied writes, stale steps and four owned JVM crashes per server. Three offline non-OP players; twelve JVM lifecycles per server. Overlaps frozen protocol-task P11 queue; no real settlement, humans, power-loss or performance acceptance.','source_sha256':frozen_hashes,'plugin_sha256':expected,'lifecycle':'running','worker_pid':os.getpid(),'runs':[],'started_at':datetime.datetime.now(datetime.timezone.utc).isoformat()}
def save():
 temp=state_path.with_suffix('.tmp');temp.write_text(json.dumps(state,indent=2)+'\n');temp.replace(state_path)
save()
try:
 for kind,build in [('paper',132),('folia',14)]:
  assert all(hashlib.sha256((root/name).read_bytes()).hexdigest()==digest for name,digest in frozen_hashes.items())
  prefix=f'ecology-storage-access-runtime-{kind}-20261125';runtime=Path(f'/home/add/StarGenesis/.work/workshop-final-console-{kind}')
  command=['node','scripts/shared_ecology_recovery_smoke.mjs','--kind',kind,'--java','/usr/lib/jvm/java-21-openjdk-amd64/bin/java','--server-jar',f'/home/add/StarGenesis/.work/server-artifacts/{kind}-1.21.11-{build}.jar','--plugin-jar',str(root/'.work/ecology-storage-access-java21.jar'),'--runtime-directory',str(runtime),'--directory',str(root/'.work'/prefix),'--result',str(root/'.work'/f'{prefix}.json'),'--eula',str(runtime/'eula.txt'),'--storage-access-checks','--input-admission','--fault-seconds','180']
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
