import hashlib,json,platform
from run import ROOT,WORK,run
sha=lambda b:hashlib.sha256(b).hexdigest()
assert json.loads((WORK/'validation-sequence-command.json').read_text())['exit_code']==0
plan=dict(order=[['baseline','java21'],['java21','baseline'],['baseline','java21']],warmup_ms=2000,sample_ms=500,rounds=5,
 java='/usr/lib/jvm/java-21-openjdk-amd64/bin/java',jvm=['-Xms256m','-Xmx256m','-XX:+UseG1GC','-XX:ActiveProcessorCount=2'],
 cases=['identifier','program-64'],artifacts={label:json.loads((WORK/'artifacts.json').read_text())[label]['sha256'] for label in ['baseline','java21']},
 program_sha256=sha((WORK/'inputs/program-64.json').read_bytes()),shared_host=True,no_concurrent_task_build_or_service=True,platform=platform.platform())
(WORK/'measurement-plan.json').write_text(json.dumps(plan,indent=2)+'\n')
for pair,order in enumerate(plan['order']):
 for case in plan['cases']:
  for label in order:
   plugin=WORK/'baseline.jar' if label=='baseline' else WORK/'java21/plugin.jar'
   main=['dev.stargenesis.design.IdentifierAllocationProbe'] if case=='identifier' else ['DesignCodecAllocationProbe','measure-lifecycle',str(WORK/'inputs/program-64.json')]
   run(f'pair-{pair}-{case}-{label}',[plan['java'],*plan['jvm'],'-cp',str(plugin)+':'+str(WORK/'probe-classes'),*main,str(plan['warmup_ms']),str(plan['sample_ms'])])
