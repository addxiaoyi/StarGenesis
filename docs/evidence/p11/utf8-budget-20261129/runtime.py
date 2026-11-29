import hashlib
import json
import sys
from pathlib import Path
from run import ROOT, WORK, run

sys.path.insert(0, str(WORK / 'load-scripts'))
sys.path.insert(0, str(WORK / 'reviewers'))
from audit_benchmark_evidence import audit as metrics
from audit_personal_records import audit as records
from audit_transition_fields import audit as fields

assert json.loads((WORK / 'measurement-state.json').read_text())['lifecycle'] == 'completed'
sha = lambda p: hashlib.sha256(p.read_bytes()).hexdigest()
plan = dict(duration_seconds=180, plugin_sha256=sha(WORK / 'java21/plugin.jar'),
    g1_reserve_percent=20, heap_cap_mib=512, heap_gate_mib=480,
    scripts={p.name:sha(p) for p in (WORK / 'load-scripts').iterdir() if p.is_file()},
    reviewer_hashes={p.name:sha(p) for p in (WORK / 'reviewers').iterdir() if p.is_file()},
    restart_sha256=sha(WORK / 'restart.mjs'),
    scope='Bounded functional regression of the exact UTF-8-budget candidate, explicit reserve20, four non-OP offline clients, six personal domains. Shared host; no task-owned concurrent builds, tests or services. Not a new 30-minute gate, all-systems load or human/hardware acceptance.')
with (WORK / 'runtime-plan.json').open('x') as output: json.dump(plan, output, indent=2); output.write('\n')
state = dict(lifecycle='running', completed=[])
def save(): (WORK / 'runtime-state.json').write_text(json.dumps(state, indent=2) + '\n')
save()
try:
    for index, kind in enumerate(['paper', 'folia']):
        label = kind + '-candidate'; state['current'] = label; save()
        assert sha(WORK / 'java21/plugin.jar') == plan['plugin_sha256']
        command = ['node', str(WORK / 'load-scripts/server_benchmark.mjs'), '--kind', kind, '--workload', 'personal-storage',
            '--server-jar', '/home/add/StarGenesis/.work/server-artifacts/' + kind + '-1.21.11-' + ('132' if kind == 'paper' else '14') + '.jar',
            '--runtime-directory', '/home/add/StarGenesis/.work/workshop-final-console-' + kind,
            '--plugin-jar', str(WORK / 'java21/plugin.jar'), '--directory', str(WORK / label),
            '--result', str(WORK / (label + '.json')), '--java', '/usr/lib/jvm/java-21-openjdk-amd64/bin/java',
            '--port', str(25800 + index), '--duration-seconds', '180', '--sample-seconds', '15',
            '--memory-sample-seconds', '15', '--work-interval-seconds', '2', '--gc-log', '--g1-reserve-percent', '20',
            '--allow-concurrent-java', '--environment-note', plan['scope'], '--accept-eula']
        run(label, command)
        raw = json.loads((WORK / (label + '.json')).read_text())
        review = metrics(raw, (WORK / label / 'benchmark-gc.log').read_text().splitlines(), plan['plugin_sha256'])
        assert review['evidence_consistent'] and raw['passed'] and review['all_observed_heap_at_most_480_mib']
        persisted = records(WORK / label, raw['workload']); persisted['document_transitions'] = fields(WORK / label)
        for suffix, data in [('metrics', review), ('records', persisted)]:
            (WORK / (label + '-' + suffix + '.json')).write_text(json.dumps(data, indent=2) + '\n')
        run(kind + '-restart', ['node', str(WORK / 'restart.mjs'), str(WORK / (label + '.json')),
            str(WORK / label), str(WORK / (kind + '-restart.json'))])
        state['completed'].append(label); save()
    state['lifecycle'] = 'completed'; save()
except BaseException as failure:
    state.update(lifecycle='failed', error=repr(failure)); save(); raise
