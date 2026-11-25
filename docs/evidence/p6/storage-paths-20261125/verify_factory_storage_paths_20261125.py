from pathlib import Path
import os, subprocess, hashlib, json, xml.etree.ElementTree as ET, shutil, datetime, zipfile
root=Path('/home/add/stargenesis'); state_path=root/'.work/factory-storage-paths-build-sequence-20261125.json'
assert not state_path.exists()
source_files=['stargenesis-paper/src/main/java/dev/stargenesis/paper/'+name+'.java' for name in ['FactoryStoragePaths', 'FactoryCheckpointStore', 'FactoryOrganizationStore', 'FactoryRelayReceiptStore', 'FactoryRelayTransactionStore']]+['stargenesis-paper/src/test/java/dev/stargenesis/paper/FactoryStoragePathsTest.java','scripts/protocol_proxy_smoke.mjs']
sha=lambda path:hashlib.sha256(Path(path).read_bytes()).hexdigest()
source_hashes={name:sha(root/name) for name in source_files}
state={'lifecycle':'running','worker_pid':os.getpid(),'source_sha256':source_hashes,'started_at':datetime.datetime.now(datetime.timezone.utc).isoformat(),'builds':[]}
def save():
 temp=state_path.with_suffix('.tmp');temp.write_text(json.dumps(state,indent=2)+'\n');temp.replace(state_path)
save()
try:
 for jdk,location in [(21,'/usr/lib/jvm/java-21-openjdk-amd64'),(25,'/opt/java/zulu25')]:
  assert all(sha(root/name)==value for name,value in source_hashes.items())
  env=os.environ.copy();env.update(JAVA_HOME=location,PATH=location+'/bin:'+env['PATH'],MAVEN_OPTS='-Xmx768m -XX:ActiveProcessorCount=2')
  prefix=f'factory-storage-paths-java{jdk}-20261125'
  summary={'jdk':jdk,'java':location+'/bin/java'};state['builds'].append(summary);save()
  with (root/'.work'/f'{prefix}-verify.log').open('x') as log:
   run=subprocess.run(['sh','mvnw','-B','-ntp','-DargLine=-Xmx512m -XX:ActiveProcessorCount=2','clean','verify'],cwd=root,env=env,stdout=log,stderr=subprocess.STDOUT)
  assert run.returncode==0,f'JDK {jdk} verify failed'
  counts=dict.fromkeys(['tests','failures','errors','skipped'],0)
  suites={}
  for path in root.glob('*/target/surefire-reports/TEST-*.xml'):
   attrs=ET.parse(path).getroot().attrib
   suites[attrs['name']]={key:int(attrs.get(key,0)) for key in counts}
   for key in counts:counts[key]+=int(attrs.get(key,0))
  assert counts==dict(tests=654,failures=0,errors=0,skipped=0),counts
  jar=root/'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar';frozen=root/f'.work/factory-storage-paths-java{jdk}.jar'
  assert not frozen.exists();shutil.copy2(jar,frozen)
  sdk=root/f'.work/factory-storage-paths-sdk-java{jdk}.jar'
  assert not sdk.exists();shutil.copy2(root/'stargenesis-integrations/target/stargenesis-integrations-4.0.0-SNAPSHOT.jar',sdk)
  summary['sdk_sha256']=sha(sdk)
  with zipfile.ZipFile(root/f'.work/arena-directory-delete-java{jdk}.jar') as before,zipfile.ZipFile(frozen) as after:
   changed=[name for name in after.namelist() if name not in before.namelist() or before.read(name)!=after.read(name)]
   removed=set(before.namelist())-set(after.namelist());assert not removed,removed
   allowed=['dev/stargenesis/paper/'+name for name in ['FactoryStoragePaths', 'FactoryCheckpointStore', 'FactoryOrganizationStore', 'FactoryRelayReceiptStore', 'FactoryRelayTransactionStore']]
   assert all(any(name==prefix+'.class' or name.startswith(prefix+'$') for prefix in allowed) for name in changed),changed
  summary.update(counts=counts,suites=suites,plugin_sha256=sha(frozen),changed_entries=changed);save()
  with (root/'.work'/f'{prefix}-signing.log').open('x') as log:
   run=subprocess.run(['node','--test','scripts/design_exchange_interop.test.mjs','scripts/organization_signer.test.mjs'],cwd=root,env=env,stdout=log,stderr=subprocess.STDOUT)
  assert run.returncode==0,f'JDK {jdk} signing checks failed'
  summary.update(signing_checks=28,signing_exit_code=run.returncode);save()
  (root/'.work'/f'{prefix}.json').write_text(json.dumps(summary,indent=2)+'\n')
 shutil.copy2(root/'.work/factory-storage-paths-java21.jar',root/'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar')
 state.update(lifecycle='completed',passed=True)
except BaseException as failure:
 state.update(lifecycle='failed',passed=False,error=repr(failure));raise
finally:
 state['finished_at']=datetime.datetime.now(datetime.timezone.utc).isoformat();save()
