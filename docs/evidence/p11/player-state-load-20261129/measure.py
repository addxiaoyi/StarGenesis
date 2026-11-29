import hashlib
import json
import platform
from run import WORK, run

assert json.loads((WORK/'java25-verify-command.json').read_text())['exit_code'] == 0
assert json.loads((WORK/'file-review.log').read_text())['exact_bytes_and_exceptions_equal']
plan = dict(order=[['baseline','java21'],['java21','baseline'],['baseline','java21']],
            fields=[1,2,8], field_bytes=256, warmup_ms=1500, sample_ms=500, samples=5,
            java='/usr/lib/jvm/java-21-openjdk-amd64/bin/java',
            jvm=['-Xms256m','-Xmx256m','-XX:+UseG1GC','-XX:ActiveProcessorCount=2'],
            platform=platform.platform(), shared_host=True, no_concurrent_task_build_or_service=True,
            includes_real_files_and_directory_barriers=True, artifacts=json.loads((WORK/'artifacts.json').read_text()))
(WORK/'measurement-plan.json').write_text(json.dumps(plan, indent=2)+'\n')
dependencies = (WORK/'probe-dependencies.txt').read_text()
for pair, order in enumerate(plan['order']):
    for count in plan['fields']:
        for label in order:
            name = f'pair-{pair}-fields-{count}-{label}'
            plugin = WORK/'baseline.jar' if label == 'baseline' else WORK/'java21/plugin.jar'
            classpath = ':'.join([str(WORK/'probe-classes'),str(plugin),dependencies])
            run(name, [plan['java'],*plan['jvm'],'-cp',classpath,'dev.stargenesis.paper.PlayerStateLoadProbe',
                       'measure',str(WORK/(name+'-data')),str(count),str(plan['warmup_ms']),str(plan['sample_ms'])])
