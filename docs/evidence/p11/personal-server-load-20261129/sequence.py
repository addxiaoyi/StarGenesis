import datetime
import hashlib
import json
import os
from pathlib import Path
import sys

from run import WORK, run

sys.path.insert(0, str(WORK / 'reviewers'))
sys.path.insert(0, str(WORK / 'load-scripts'))
from audit_benchmark_evidence import audit as metrics
from audit_personal_records import audit as records

def now():
    return datetime.datetime.now(datetime.timezone.utc).isoformat()

def check_inputs(plan):
    assert hashlib.sha256((WORK / 'frozen/plugin.jar').read_bytes()).hexdigest() == plan['plugin_sha256']
    for folder, hashes in [('load-scripts', plan['script_hashes']), ('reviewers', plan['reviewer_hashes'])]:
        for name, digest in hashes.items():
            assert hashlib.sha256((WORK / folder / name).read_bytes()).hexdigest() == digest

plan = json.loads((WORK / 'load-plan.json').read_text())
state = dict(pid=os.getpid(), started_utc=now(), profiles=[], lifecycle='running')
state_path = WORK / 'sequence-state.json'
assert not state_path.exists()
state_path.write_text(json.dumps(state, indent=2) + '\n')
for index, kind in enumerate(['paper', 'folia']):
    check_inputs(plan)
    label = kind + '-default'
    directory = WORK / label
    server_jar = '/home/add/StarGenesis/.work/server-artifacts/' + kind + '-1.21.11-' + ('132' if kind == 'paper' else '14') + '.jar'
    runtime = '/home/add/StarGenesis/.work/workshop-final-console-' + kind
    command = ['node', str(WORK / 'load-scripts/server_benchmark.mjs'), '--kind', kind,
               '--workload', 'personal-storage', '--server-jar', server_jar,
               '--plugin-jar', str(WORK / 'frozen/plugin.jar'), '--runtime-directory', runtime,
               '--directory', str(directory), '--result', str(WORK / (label + '.json')),
               '--java', '/usr/lib/jvm/java-21-openjdk-amd64/bin/java', '--port', str(25791 + index),
               '--duration-seconds', str(plan['duration_seconds']), '--sample-seconds', str(plan['sample_seconds']),
               '--memory-sample-seconds', str(plan['memory_sample_seconds']),
               '--work-interval-seconds', str(plan['work_interval_seconds']), '--allow-concurrent-java',
               '--environment-note', 'Shared development host; four offline clients; no task-owned concurrent build/server; six personal storage domains only.',
               '--gc-log', '--accept-eula']
    try:
        run(label, command)
    except SystemExit:
        pass  # A consistent heap-gate failure is retained and does not prevent the other profile.
    raw = json.loads((WORK / (label + '.json')).read_text())
    assert raw['lifecycle'] == 'completed' and not raw.get('error') and not raw.get('cleanup_errors'), raw.get('error')
    assert raw['server_exit']['code'] == 0 and raw['measured_duration_seconds'] >= 1800
    assert raw['workload']['rounds'] >= plan['minimum_rounds']
    metric_report = metrics(raw, (directory / 'benchmark-gc.log').read_text().splitlines(), plan['plugin_sha256'])
    assert metric_report['evidence_consistent'], metric_report['issues']
    record_report = records(directory, raw['workload'])
    for name, report in [('metrics', metric_report), ('records', record_report)]:
        with (WORK / (label + '-' + name + '.json')).open('x') as output:
            output.write(json.dumps(report, ensure_ascii=False, indent=2) + '\n')
    state['profiles'].append(dict(label=label, finished_utc=now(), passed=raw['passed'],
                                  all_heap_passed=metric_report['all_observed_heap_at_most_480_mib'],
                                  transactions=record_report['transactions']))
    state_path.write_text(json.dumps(state, indent=2) + '\n')
check_inputs(plan)
state.update(lifecycle='completed', finished_utc=now())
state_path.write_text(json.dumps(state, indent=2) + '\n')
print(json.dumps(state), flush=True)
