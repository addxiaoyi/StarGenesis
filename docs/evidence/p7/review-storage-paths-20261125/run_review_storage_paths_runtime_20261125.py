from pathlib import Path
import subprocess,json,os,datetime,hashlib
root=Path('/home/add/stargenesis');state_path=root/'.work/review-storage-paths-runtime-sequence-20261125.json'
assert not state_path.exists()
expected='1190f247a064c376f879d4e63eb50b25f12783fbdcc9c4c662de03a1c569cdca'
assert hashlib.sha256((root/'.work/review-storage-paths-java21.jar').read_bytes()).hexdigest()==expected
frozen_files=['scripts/arena_review_path_scenario.mjs','scripts/arena_recovery_smoke.mjs','scripts/arena_review_sign.mjs','scripts/design_exchange.mjs','scripts/server_benchmark.mjs','scripts/fixtures/ArenaRecoveryFixtures.java','stargenesis-paper/src/main/resources/config.yml']
frozen_hashes={name:hashlib.sha256((root/name).read_bytes()).hexdigest() for name in frozen_files}
state={'scope':'Shared host review directory and terminal cleanup faults through real import, approve, reject, query and recover commands; original trust/review/publication access and restart regression. One offline reviewer per server. No real settlement, humans, power-loss or performance acceptance; previous frozen P11 runs already completed.','source_sha256':frozen_hashes,'plugin_sha256':expected,'lifecycle':'running','worker_pid':os.getpid(),'runs':[],'started_at':datetime.datetime.now(datetime.timezone.utc).isoformat()}
def save():
 temp=state_path.with_suffix('.tmp');temp.write_text(json.dumps(state,indent=2)+'\n');temp.replace(state_path)
save()
try:
 for kind,build in [('paper',132),('folia',14)]:
  assert all(hashlib.sha256((root/name).read_bytes()).hexdigest()==digest for name,digest in frozen_hashes.items())
  prefix=f'review-storage-paths-runtime-{kind}-20261125';runtime=Path(f'/home/add/StarGenesis/.work/workshop-final-console-{kind}')
  command=['node','scripts/arena_recovery_smoke.mjs','--kind',kind,'--java','/usr/lib/jvm/java-21-openjdk-amd64/bin/java','--server-jar',f'/home/add/StarGenesis/.work/server-artifacts/{kind}-1.21.11-{build}.jar','--plugin-jar',str(root/'.work/review-storage-paths-java21.jar'),'--runtime-directory',str(runtime),'--directory',str(root/'.work'/prefix),'--result',str(root/'.work'/f'{prefix}.json'),'--eula',str(runtime/'eula.txt'),'--trust-storage-access-checks','--review-storage-access-checks','--published-storage-access-checks','--review-path-checks']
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
