import hashlib,json,os,platform,sys
from pathlib import Path
from run import WORK,run
variant=sys.argv[1]
jar=WORK/variant/'plugin.jar'
if variant not in ['baseline','java21']:raise ValueError(variant)
identity=WORK/(variant+'-measurement-environment.json')
with identity.open('x') as out:
 json.dump({'platform':platform.platform(),'cpu_count':os.cpu_count(),'cpu_model':next((l.split(':',1)[1].strip() for l in Path('/proc/cpuinfo').read_text().splitlines() if l.startswith('model name')),None),'mem_available':next(l for l in Path('/proc/meminfo').read_text().splitlines() if l.startswith('MemAvailable:')),'plugin_sha256':hashlib.sha256(jar.read_bytes()).hexdigest(),'java':'/usr/lib/jvm/java-21-openjdk-amd64/bin/java','jvm':['-Xms256m','-Xmx256m','-XX:+UseG1GC','-XX:ActiveProcessorCount=2'],'isolated_fresh_jvm':True,'shared_host':True,'no_concurrent_task_build_or_server':True},out,indent=2)
for fork in range(3):
 for name in ['program','program-64','at-limit']:
  command=['/usr/lib/jvm/java-21-openjdk-amd64/bin/java','-Xms256m','-Xmx256m','-XX:+UseG1GC','-XX:ActiveProcessorCount=2','-cp',str(jar)+':'+str(WORK/'probe-classes'),'DesignCodecAllocationProbe','measure',str(WORK/'inputs'/(name+'.json')),'2000','400']
  run(f'{variant}-measure-{name}-{fork}',command)
