import hashlib,json,subprocess,time
from pathlib import Path
from run import ROOT,WORK,run

plan=json.loads((WORK/'profile-plan.json').read_text());result=WORK/'current-profile.json';directory=WORK/'current-profile'
command=['node',str(WORK/'tools/server_benchmark.mjs'),'--kind','paper','--workload','personal-storage',
 '--server-jar','/home/add/StarGenesis/.work/server-artifacts/paper-1.21.11-132.jar','--plugin-jar',str(WORK/'current.jar'),
 '--runtime-directory','/home/add/StarGenesis/.work/workshop-final-console-paper','--directory',str(directory),'--result',str(result),
 '--java','/usr/lib/jvm/java-21-openjdk-amd64/bin/java','--port',str(plan['port']),'--duration-seconds',str(plan['duration_seconds']),
 '--sample-seconds','15','--memory-sample-seconds','15','--work-interval-seconds','2','--allow-concurrent-java','--environment-note',plan['scope'],'--gc-log','--accept-eula']
with (WORK/'current-profile-runner.log').open('x') as log:
 p=subprocess.Popen(['python3','-B',str(WORK/'run.py'),'current-profile',*command],cwd=ROOT,stdout=log,stderr=subprocess.STDOUT)
 info={'pid':p.pid,'command':command};(WORK/'current-profile-runner.json').write_text(json.dumps(info,indent=2)+'\n')
 try:
  deadline=time.monotonic()+240
  while True:
   assert p.poll() is None,'Server stopped before profile'
   if result.exists():
    raw=json.loads(result.read_text())
    if raw.get('benchmark_started_at'):break
   assert time.monotonic()<deadline,'Preparation deadline'
   time.sleep(.5)
  ready=time.monotonic();pid=raw['server_process']['pid'];jcmd='/usr/lib/jvm/java-21-openjdk-amd64/bin/jcmd'
  run('jfr-configure',[jcmd,str(pid),'JFR.configure','stackdepth=128'])
  run('jfr-start',[jcmd,str(pid),'JFR.start','name=heap-diagnosis','settings=profile','duration=120s','filename='+str(WORK/'current.jfr')])
  while time.monotonic()-ready<plan['histogram_after_seconds']:
   assert p.poll() is None,'Server stopped before histogram'
   time.sleep(1)
  run('live-histogram',[jcmd,str(pid),'GC.class_histogram'])
  (WORK/'live-histogram.log').chmod(0o600)
 finally:
  info['exit_code']=p.wait();(WORK/'current-profile-runner.json').write_text(json.dumps(info,indent=2)+'\n')
raw=json.loads(result.read_text());assert info['exit_code'] in [0,1]
assert raw['lifecycle']=='completed' and not raw.get('error') and not raw.get('cleanup_errors') and raw['server_exit']['code']==0
(WORK/'current.jfr').chmod(0o600)
run('current-full-stacks',['/usr/lib/jvm/java-21-openjdk-amd64/bin/jfr','print','--json','--stack-depth','128','--events','jdk.ObjectAllocationSample',str(WORK/'current.jfr')])
(WORK/'current-full-stacks.log').chmod(0o600)
print(json.dumps({'passed':raw['passed'],'transactions':raw['workload']['transactions'],'jfr_sha256':hashlib.sha256((WORK/'current.jfr').read_bytes()).hexdigest()}),flush=True)
