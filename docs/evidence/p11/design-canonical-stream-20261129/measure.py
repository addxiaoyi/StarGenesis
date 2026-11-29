import hashlib
import json
import platform
from pathlib import Path
import sys
import time
from run import WORK, run

record = WORK / 'validation-command.json'
while True:
    state = json.loads(record.read_text())
    if 'exit_code' in state:
        assert state['exit_code'] == 0, state
        break
    assert Path('/proc', str(state['pid'])).exists(), 'Existing validation stopped without an outcome'
    time.sleep(2)
plan = dict(order=[['baseline', 'java21'], ['java21', 'baseline'], ['baseline', 'java21']],
    inputs=['program', 'program-64', 'at-limit'], java='/usr/lib/jvm/java-21-openjdk-amd64/bin/java',
    jvm=['-Xms256m', '-Xmx256m', '-XX:+UseG1GC', '-XX:ActiveProcessorCount=2'],
    mode='measure-lifecycle', warmup_ms=4000, sample_ms=1000, rounds=5,
    shared_host=True, no_concurrent_task_build_or_service=True,
    platform=platform.platform(),
    probe_sha256=hashlib.sha256((WORK / 'DesignCodecAllocationProbe.java').read_bytes()).hexdigest(),
    class_hashes={p.name:hashlib.sha256(p.read_bytes()).hexdigest() for p in (WORK / 'probe-classes').glob('*.class')},
    input_hashes={name:hashlib.sha256((WORK / 'inputs' / (name + '.json')).read_bytes()).hexdigest()
        for name in ['program', 'program-64', 'at-limit']},
    artifacts={label:hashlib.sha256((WORK / 'baseline.jar' if label == 'baseline' else WORK / label / 'plugin.jar').read_bytes()).hexdigest()
        for label in ['baseline', 'java21']})
(WORK / 'measurement-plan.json').write_text(json.dumps(plan, indent=2) + '\n')
run('measurement-host-before', ['ps', '-eo', 'pid,ppid,comm,pcpu,pmem'])
state = dict(lifecycle='running', completed=[])
path = WORK / 'measurement-state.json'
def save(): path.write_text(json.dumps(state, indent=2) + '\n')
save()
try:
    for pair, labels in enumerate(plan['order']):
        for name in plan['inputs']:
            for label in labels:
                state['current'] = f'pair-{pair}-{name}-{label}'; save()
                run(state['current'], [plan['java'], *plan['jvm'], '-cp',
                    str(WORK / 'baseline.jar' if label == 'baseline' else WORK / label / 'plugin.jar') + ':' + str(WORK / 'probe-classes'),
                    'DesignCodecAllocationProbe', plan['mode'], str(WORK / 'inputs' / (name + '.json')),
                    str(plan['warmup_ms']), str(plan['sample_ms'])])
                state['completed'].append(state['current']); save()
    state['lifecycle'] = 'completed'; save()
except BaseException as failure:
    state.update(lifecycle='failed', error=repr(failure)); save(); raise

run('measurement-host-after', ['ps', '-eo', 'pid,ppid,comm,pcpu,pmem'])
