from pathlib import Path
import subprocess,json,os,datetime,hashlib
root=Path('/home/add/stargenesis');work=root/'.work';state_path=work/'settlement-storage-access-runtime-sequence-20261125.json'
assert not state_path.exists()
build=json.loads((work/'settlement-storage-access-build-sequence-20261125.json').read_text());assert build['lifecycle']=='completed' and build['passed']
expected=build['builds'][0]['plugin_sha256'];sdk_expected=build['builds'][0]['sdk_sha256']
sha=lambda path:hashlib.sha256(Path(path).read_bytes()).hexdigest()
assert sha(work/'settlement-storage-access-java21.jar')==expected
assert sha(work/'settlement-storage-access-sdk-java21.jar')==sdk_expected
sources=['scripts/settlement_recovery_smoke.mjs','scripts/server_benchmark.mjs','stargenesis-paper/src/main/resources/config.yml']+['scripts/fixtures/settlement-observer/'+name for name in ['SettlementFixture.java','plugin.yml','MANIFEST.MF']]
source_hashes={name:sha(root/name) for name in sources}
state={'lifecycle':'running','worker_pid':os.getpid(),'started_at':datetime.datetime.now(datetime.timezone.utc).isoformat(),'plugin_sha256':expected,'sdk_sha256':sdk_expected,'source_sha256':source_hashes,'runs':[],
       'scope':'Shared local host with frozen protocol-task P11 queue. Seeded sagas and synthetic receipt-only provider; no transfers, real settlement or performance acceptance.'}
def save():
 temp=state_path.with_suffix('.tmp');temp.write_text(json.dumps(state,indent=2)+'\n');temp.replace(state_path)
save()
try:
 for kind,build_number in [('paper',132),('folia',14)]:
  assert all(sha(root/name)==digest for name,digest in source_hashes.items())
  prefix=f'settlement-storage-access-runtime-{kind}-20261125';runtime=f'/home/add/StarGenesis/.work/workshop-final-console-{kind}'
  command=['node','scripts/settlement_recovery_smoke.mjs','--kind',kind,'--java','/usr/lib/jvm/java-21-openjdk-amd64/bin/java',
           '--server-jar',f'/home/add/StarGenesis/.work/server-artifacts/{kind}-1.21.11-{build_number}.jar',
           '--plugin-jar',str(work/'settlement-storage-access-java21.jar'),'--sdk-jar',str(work/'settlement-storage-access-sdk-java21.jar'),
           '--runtime-directory',runtime,'--directory',str(work/prefix),'--result',str(work/(prefix+'.json')),'--eula',runtime+'/eula.txt']
  record={'kind':kind,'command':command,'result':str(work/(prefix+'.json')),'started_at':datetime.datetime.now(datetime.timezone.utc).isoformat()};state['runs'].append(record);save()
  with (work/(prefix+'-launch.log')).open('x') as log:
   process=subprocess.Popen(command,cwd=root,stdin=subprocess.DEVNULL,stdout=log,stderr=subprocess.STDOUT);record['worker_pid']=process.pid;save();record['exit_code']=process.wait()
  raw=json.loads(Path(record['result']).read_text());record.update(passed=raw['passed'],checks=len(raw['checks']),finished_at=datetime.datetime.now(datetime.timezone.utc).isoformat());save()
  assert record['exit_code']==0 and record['passed'] and record['checks']==31,record
 state.update(lifecycle='completed',passed=True)
except BaseException as failure:
 state.update(lifecycle='failed',passed=False,error=repr(failure));raise
finally:
 state['finished_at']=datetime.datetime.now(datetime.timezone.utc).isoformat();save()
