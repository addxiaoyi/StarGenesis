from pathlib import Path
import subprocess, json, os, datetime, hashlib
root=Path('/home/add/stargenesis'); state_path=root/'.work/ecology-admission-runtime-sequence-20261125.json'
expected='d5a3c2d3e78bb8c471cc9abc7b44c3b6966be3c5dff4bf92c03a7eff656bcf63'
sha=lambda path:hashlib.sha256(Path(path).read_bytes()).hexdigest()
assert not state_path.exists() and sha(root/'.work/ecology-admission-java21.jar')==expected
sources=['scripts/shared_ecology_recovery_smoke.mjs','scripts/server_benchmark.mjs','scripts/protocol_proxy_smoke_helpers.mjs','scripts/fixtures/arena-input/ArenaInputFixture.java','scripts/fixtures/arena-input/plugin.yml']
source_hashes={name:sha(root/name) for name in sources}
state={'lifecycle':'running','worker_pid':os.getpid(),'plugin_sha256':expected,'source_sha256':source_hashes,'runs':[],'started_at':datetime.datetime.now(datetime.timezone.utc).isoformat()}
def save():
 temp=state_path.with_suffix('.tmp');temp.write_text(json.dumps(state,indent=2)+'\n');temp.replace(state_path)
save()
try:
 for kind,build in [('paper',132),('folia',14)]:
  assert all(sha(root/name)==digest for name,digest in source_hashes.items())
  prefix=f'ecology-admission-runtime-{kind}-20261125';runtime=Path(f'/home/add/StarGenesis/.work/workshop-final-console-{kind}')
  assert 'eula=true' in (runtime/'eula.txt').read_text()
  command=['node','scripts/shared_ecology_recovery_smoke.mjs','--kind',kind,'--java','/usr/lib/jvm/java-21-openjdk-amd64/bin/java','--server-jar',f'/home/add/StarGenesis/.work/server-artifacts/{kind}-1.21.11-{build}.jar','--plugin-jar',str(root/'.work/ecology-admission-java21.jar'),'--runtime-directory',str(runtime),'--directory',str(root/'.work'/prefix),'--result',str(root/'.work'/f'{prefix}.json'),'--eula',str(runtime/'eula.txt'),'--input-admission','--fault-seconds','180']
  record={'kind':kind,'command':command,'started_at':datetime.datetime.now(datetime.timezone.utc).isoformat()};state['runs'].append(record);save()
  with (root/'.work'/f'{prefix}-launch.log').open('x') as log:
   child=subprocess.Popen(command,cwd=root,stdin=subprocess.DEVNULL,stdout=log,stderr=subprocess.STDOUT);record['worker_pid']=child.pid;save();record['exit_code']=child.wait()
  data=json.loads((root/'.work'/f'{prefix}.json').read_text());record['passed']=data['passed'];record['checks']=len(data['checks']);record['finished_at']=datetime.datetime.now(datetime.timezone.utc).isoformat();save()
  assert record['exit_code']==0 and record['passed'] and record['checks']==57,(prefix,data.get('error'))
 state.update(lifecycle='completed',passed=True)
except BaseException as failure:
 state.update(lifecycle='failed',passed=False,error=repr(failure));raise
finally:
 state['finished_at']=datetime.datetime.now(datetime.timezone.utc).isoformat();save()
