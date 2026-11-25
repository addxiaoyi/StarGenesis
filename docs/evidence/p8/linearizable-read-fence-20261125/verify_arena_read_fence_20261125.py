from pathlib import Path
import os,subprocess,hashlib,json,xml.etree.ElementTree as ET,shutil,datetime
root=Path('/home/add/stargenesis');state_path=root/'.work/arena-read-fence-build-sequence-20261125.json'
assert not state_path.exists()
state={'lifecycle':'running','worker_pid':os.getpid(),'started_at':datetime.datetime.now(datetime.timezone.utc).isoformat(),'builds':[]}
def save():
 temp=state_path.with_suffix('.tmp');temp.write_text(json.dumps(state,indent=2)+'\n');temp.replace(state_path)
save()
try:
 for jdk,location in [(21,'/usr/lib/jvm/java-21-openjdk-amd64'),(25,'/opt/java/zulu25')]:
  env=os.environ.copy();env.update(JAVA_HOME=location,PATH=location+'/bin:'+env['PATH'],MAVEN_OPTS='-Xmx768m -XX:ActiveProcessorCount=2')
  prefix=f'arena-read-fence-java{jdk}-20261125'
  summary={'jdk':jdk,'java':location+'/bin/java'};state['builds'].append(summary);save()
  with (root/'.work'/f'{prefix}-verify.log').open('x') as log:
   run=subprocess.run(['sh','mvnw','-B','-ntp','-DargLine=-Xmx512m -XX:ActiveProcessorCount=2','clean','verify'],cwd=root,env=env,stdout=log,stderr=subprocess.STDOUT)
  assert run.returncode==0,f'JDK {jdk} failed'
  counts=dict.fromkeys(['tests','failures','errors','skipped'],0)
  for path in root.glob('*/target/surefire-reports/TEST-*.xml'):
   attrs=ET.parse(path).getroot().attrib
   for key in counts:counts[key]+=int(attrs.get(key,0))
  assert counts==dict(tests=466,failures=0,errors=0,skipped=0),counts
  jar=root/'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar';digest=hashlib.sha256(jar.read_bytes()).hexdigest()
  frozen=root/f'.work/arena-read-fence-java{jdk}.jar';assert not frozen.exists();shutil.copy2(jar,frozen)
  summary.update(counts=counts,plugin_sha256=digest);save()
  with (root/'.work'/f'{prefix}-signing.log').open('x') as log:
   run=subprocess.run(['node','--test','scripts/design_exchange_interop.test.mjs','scripts/organization_signer.test.mjs'],cwd=root,env=env,stdout=log,stderr=subprocess.STDOUT)
  assert run.returncode==0,f'JDK {jdk} signing checks failed'
  summary.update(signing_checks=28,signing_exit_code=run.returncode);save()
  for scenario,script,extra,checks in [('read-fence','arena_cluster_read_fence.py',[],7),('store-faults','arena_cluster_faults.py',['--tls'],16)]:
   case=f'{prefix}-{scenario}';directory=root/'.work'/case;result=root/'.work'/f'{case}.json'
   with (root/'.work'/f'{case}-launch.log').open('x') as log:
    command=['python3','scripts/'+script,'--etcd',str(root/'.work/etcd-3.7.4/etcd'),'--java',location+'/bin/java','--plugin-jar',str(frozen),'--directory',str(directory),'--result',str(result),*extra]
    run=subprocess.run(command,cwd=root,env=env,stdout=log,stderr=subprocess.STDOUT)
   data=json.loads(result.read_text()); assert run.returncode==0 and data['passed'] and len(data['checks'])==checks,(case,data.get('error'))
   summary[scenario]={'result':str(result),'exit_code':run.returncode,'checks':checks,'passed':True};save()
  (root/'.work'/f'{prefix}.json').write_text(json.dumps(summary,indent=2)+'\n')
 shutil.copy2(root/'.work/arena-read-fence-java21.jar',root/'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar')
 state.update(lifecycle='completed',passed=True)
except BaseException as failure:
 state.update(lifecycle='failed',passed=False,error=repr(failure));raise
finally:
 state['finished_at']=datetime.datetime.now(datetime.timezone.utc).isoformat();save()
