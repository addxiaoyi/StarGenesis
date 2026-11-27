from pathlib import Path
import os,subprocess,shutil,json
root=Path.cwd();work=root/'.work/protocol-chip-menu-20261127'
runs=[]
def run(name,cmd,env):
 with (work/f'{name}.log').open('w') as out:
  p=subprocess.Popen(cmd,env=env,stdout=out,stderr=subprocess.STDOUT);code=p.wait()
 runs.append(dict(name=name,pid=p.pid,exit_code=code,command=cmd))
 (work/'checks-processes.json').write_text(json.dumps(runs,indent=2)+'\n')
 if code:raise SystemExit(f'{name} failed: {code}')
for j,jdk in [(21,'/usr/lib/jvm/java-21-openjdk-amd64'),(25,'/opt/java/zulu25')]:
 env=dict(os.environ,JAVA_HOME=jdk,PATH=jdk+'/bin:'+os.environ['PATH'],MAVEN_OPTS='-Xmx384m -XX:ActiveProcessorCount=2')
 run(f'java{j}-verify',['sh','mvnw','-B','-ntp','-DargLine=-Xmx192m -XX:ActiveProcessorCount=2','clean','verify'],env)
 shutil.copy2(root/'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar',work/f'java{j}.jar')
 env.update(SGDESIGN_JAVA=jdk+'/bin/java',SGDESIGN_VALIDATOR_JAR=str(work/f'java{j}.jar'))
 run(f'java{j}-signing',['node','--test','scripts/design_exchange_interop.test.mjs','scripts/organization_signer.test.mjs'],env)
shutil.copy2(work/'java21.jar',root/'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar')
run('node',['node','--test','scripts/server_benchmark.test.mjs','scripts/protocol_proxy_smoke_helpers.test.mjs','scripts/arena_review_sign.test.mjs','scripts/design_exchange.test.mjs'],os.environ)
run('python',['python3','-m','unittest','discover','-s','scripts','-p','test_audit_*.py'],os.environ)
run('boundaries',['python3','scripts/check_boundaries.py'],os.environ)
print('All checks passed')
