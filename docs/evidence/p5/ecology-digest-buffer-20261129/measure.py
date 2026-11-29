import hashlib,json,platform
from run import WORK,run
assert json.loads((WORK/'validation-command.json').read_text())['exit_code']==0
sha=lambda raw:hashlib.sha256(raw).hexdigest()
plan=dict(order=[['baseline','java21'],['java21','baseline'],['baseline','java21']],inputs=['personal-history','full-population','max-network'],java='/usr/lib/jvm/java-21-openjdk-amd64/bin/java',jvm=['-Xms256m','-Xmx256m','-XX:+UseG1GC','-XX:ActiveProcessorCount=2'],warmup_ms=3000,sample_ms=1000,rounds=5,minimum_warmup_iterations=300,minimum_sample_iterations=50,shared_host=True,no_concurrent_task_build_or_service=True,platform=platform.platform(),probe_sha256=sha((WORK/'EcologyDigestProbe.java').read_bytes()),class_hashes={str(p.relative_to(WORK/'probe-classes')):sha(p.read_bytes()) for p in (WORK/'probe-classes').rglob('*.class')},input_hashes={n:sha((WORK/'inputs'/(n+'.checkpoint')).read_bytes()) for n in ['personal-history','full-population','max-network']},artifacts={label:sha((WORK/'baseline.jar' if label=='baseline' else WORK/'java21/plugin.jar').read_bytes()) for label in ['baseline','java21']})
(WORK/'measurement-plan.json').write_text(json.dumps(plan,indent=2)+'\n')
run('measurement-host-before',['ps','-eo','pid,ppid,comm,pcpu,pmem'])
state=dict(lifecycle='running',completed=[])
def save():(WORK/'measurement-state.json').write_text(json.dumps(state,indent=2)+'\n')
save()
try:
 for pair,labels in enumerate(plan['order']):
  for name in plan['inputs']:
   for label in labels:
    key=f'pair-{pair}-{name}-{label}';state['current']=key;save();jar=WORK/'baseline.jar' if label=='baseline' else WORK/'java21/plugin.jar'
    run(key,[plan['java'],*plan['jvm'],'-cp',str(jar)+':'+str(WORK/'probe-classes'),'dev.stargenesis.paper.EcologyDigestProbe','measure',str(WORK/'inputs'/(name+'.checkpoint')),str(plan['warmup_ms']),str(plan['sample_ms'])])
    state['completed'].append(key);save()
 state['lifecycle']='completed';save()
except BaseException as failure:
 state.update(lifecycle='failed',error=repr(failure));save();raise
run('measurement-host-after',['ps','-eo','pid,ppid,comm,pcpu,pmem'])
