import datetime,hashlib,json,os,platform,subprocess
from pathlib import Path
from run import WORK,ROOT
paired=WORK/'paired';paired.mkdir()
order=[['baseline','java21'],['java21','baseline'],['baseline','java21']]
plan={'reason':'Original block-ordered comparison reports lower allocation in every case but at-limit write and writeEdited median times are 4.2% and 9.3% higher. This predefined longer alternating-order run tests persistence of that timing observation without discarding original samples.',
      'order':order,'java':'/usr/lib/jvm/java-21-openjdk-amd64/bin/java','jvm':['-Xms256m','-Xmx256m','-XX:+UseG1GC','-XX:ActiveProcessorCount=2'],
      'input_sha256':hashlib.sha256((WORK/'inputs/at-limit.json').read_bytes()).hexdigest(),'warmup_ms':4000,'sample_ms':1000,'rounds':5,
      'artifacts':{label:hashlib.sha256((WORK/label/'plugin.jar').read_bytes()).hexdigest() for label in ['baseline','java21']},
      'platform':platform.platform(),'shared_host':True,'no_concurrent_task_build_or_server':True}
(paired/'plan.json').write_text(json.dumps(plan,indent=2)+'\n')
for pair,labels in enumerate(order):
 for label in labels:
  name=f'pair-{pair}-{label}';jar=WORK/label/'plugin.jar'
  cmd=[plan['java'],*plan['jvm'],'-cp',str(jar)+':'+str(WORK/'probe-classes'),'DesignCodecAllocationProbe','measure',str(WORK/'inputs/at-limit.json'),'4000','1000']
  info={'command':cmd,'cwd':str(ROOT),'started_utc':datetime.datetime.now(datetime.timezone.utc).isoformat(),'mem_available':next(l for l in Path('/proc/meminfo').read_text().splitlines() if l.startswith('MemAvailable:'))}
  with (paired/(name+'.log')).open('x') as output:
   p=subprocess.Popen(cmd,cwd=ROOT,stdout=output,stderr=subprocess.STDOUT);info['pid']=p.pid
   (paired/(name+'-command.json')).write_text(json.dumps(info,indent=2)+'\n');info['exit_code']=p.wait()
  info['finished_utc']=datetime.datetime.now(datetime.timezone.utc).isoformat()
  (paired/(name+'-command.json')).write_text(json.dumps(info,indent=2)+'\n');print(name,info['exit_code'],flush=True)
  if info['exit_code']:raise SystemExit(info['exit_code'])
