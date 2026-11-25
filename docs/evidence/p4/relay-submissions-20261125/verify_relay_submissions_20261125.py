from pathlib import Path
import os,subprocess,hashlib,json,xml.etree.ElementTree as ET,shutil
root=Path('/home/add/stargenesis')
for jdk,location in [(21,'/usr/lib/jvm/java-21-openjdk-amd64'),(25,'/opt/java/zulu25')]:
 env=os.environ.copy();env.update(JAVA_HOME=location,PATH=location+'/bin:'+env['PATH'],MAVEN_OPTS='-Xmx768m -XX:ActiveProcessorCount=2')
 prefix=f'relay-submissions-java{jdk}-20261125'
 with (root/'.work'/f'{prefix}-verify.log').open('x') as log:
  run=subprocess.run(['sh','mvnw','-B','-ntp','-DargLine=-Xmx512m -XX:ActiveProcessorCount=2','clean','verify'],cwd=root,env=env,stdout=log,stderr=subprocess.STDOUT)
 assert run.returncode==0,f'JDK {jdk} failed'
 counts=dict.fromkeys(['tests','failures','errors','skipped'],0)
 for path in root.glob('*/target/surefire-reports/TEST-*.xml'):
  attrs=ET.parse(path).getroot().attrib
  for key in counts:counts[key]+=int(attrs.get(key,0))
 assert counts==dict(tests=466,failures=0,errors=0,skipped=0),counts
 jar=root/'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar';digest=hashlib.sha256(jar.read_bytes()).hexdigest()
 frozen=root/f'.work/relay-submissions-java{jdk}.jar';assert not frozen.exists();shutil.copy2(jar,frozen)
 with (root/'.work'/f'{prefix}-signing.log').open('x') as log:
  run=subprocess.run(['node','--test','scripts/design_exchange_interop.test.mjs','scripts/organization_signer.test.mjs'],cwd=root,env=env,stdout=log,stderr=subprocess.STDOUT)
 assert run.returncode==0,f'JDK {jdk} signing checks failed'
 summary={'java':location+'/bin/java','counts':counts,'plugin_sha256':digest,'signing_checks':28,'signing_exit_code':run.returncode}
 (root/'.work'/f'{prefix}.json').write_text(json.dumps(summary,indent=2)+'\n');print(json.dumps(summary),flush=True)
shutil.copy2(root/'.work/relay-submissions-java21.jar',root/'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar')
