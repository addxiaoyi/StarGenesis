import hashlib,json,os,platform
from pathlib import Path
from run import WORK,run
plan={'order':[['baseline','java21'],['java21','baseline'],['baseline','java21']],
      'inputs':['program','program-64','at-limit'],'java':'/usr/lib/jvm/java-21-openjdk-amd64/bin/java',
      'jvm':['-Xms256m','-Xmx256m','-XX:+UseG1GC','-XX:ActiveProcessorCount=2'],
      'warmup_ms':4000,'sample_ms':1000,'rounds':5,
      'input_hashes':{name:hashlib.sha256((WORK/'inputs'/(name+'.json')).read_bytes()).hexdigest() for name in ['program','program-64','at-limit']},
      'artifacts':{label:hashlib.sha256((WORK/label/'plugin.jar').read_bytes()).hexdigest() for label in ['baseline','java21']},
      'platform':platform.platform(),'cpu_count':os.cpu_count(),'cpu_model':next(line.split(':',1)[1].strip() for line in Path('/proc/cpuinfo').read_text().splitlines() if line.startswith('model name')),
      'shared_host':True,'no_concurrent_task_build_or_service':True,'profile_run_excluded':True}
with (WORK/'measurement-plan.json').open('x') as out:json.dump(plan,out,indent=2);out.write('\n')
for pair,labels in enumerate(plan['order']):
 for name in plan['inputs']:
  for label in labels:
   run(f'pair-{pair}-{name}-{label}',[plan['java'],*plan['jvm'],'-cp',str(WORK/label/'plugin.jar')+':'+str(WORK/'probe-classes'),
       'DesignCodecAllocationProbe','measure',str(WORK/'inputs'/(name+'.json')),str(plan['warmup_ms']),str(plan['sample_ms'])])
