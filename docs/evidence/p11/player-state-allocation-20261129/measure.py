import hashlib, json, os, platform
from pathlib import Path
from run import WORK, run

plan = {'order': [['baseline', 'java21'], ['java21', 'baseline'], ['baseline', 'java21']],
        'field_bytes': [256, 16384, 1048576], 'java': '/usr/lib/jvm/java-21-openjdk-amd64/bin/java',
        'jvm': ['-Xms256m', '-Xmx256m', '-XX:+UseG1GC', '-XX:ActiveProcessorCount=2'],
        'warmup_ms': 4000, 'sample_ms': 1000, 'rounds': 5,
        'artifacts': {label: hashlib.sha256((WORK / label / 'plugin.jar').read_bytes()).hexdigest() for label in ['baseline', 'java21']},
        'probe_sha256': hashlib.sha256((WORK / 'PlayerStateAllocationProbe.java').read_bytes()).hexdigest(),
        'platform': platform.platform(), 'cpu_count': os.cpu_count(),
        'cpu_model': next(line.split(':', 1)[1].strip() for line in Path('/proc/cpuinfo').read_text().splitlines() if line.startswith('model name')),
        'shared_host': True, 'no_concurrent_task_build_or_service': True, 'diagnostic_runs_excluded': True,
        'scope': 'In-memory SGPS codec only; no disk, worker, server or peak/resident memory claim'}
with (WORK / 'measurement-plan.json').open('x') as output: json.dump(plan, output, indent=2); output.write('\n')
for pair, labels in enumerate(plan['order']):
    for size in plan['field_bytes']:
        for label in labels:
            assert hashlib.sha256((WORK / label / 'plugin.jar').read_bytes()).hexdigest() == plan['artifacts'][label]
            run(f'pair-{pair}-{size}-{label}', [plan['java'], *plan['jvm'], '-cp',
                str(WORK / label / 'plugin.jar') + ':' + str(WORK / 'classes'),
                'dev.stargenesis.paper.PlayerStateAllocationProbe', 'measure', str(size), str(plan['warmup_ms']), str(plan['sample_ms'])])
