import datetime
import hashlib
import json
import os
from pathlib import Path
import sys
from run import WORK, run

sys.path.insert(0, str(WORK / 'load-scripts'))
sys.path.insert(0, str(WORK / 'reviewers'))
from audit_benchmark_evidence import audit as metrics
from audit_personal_records import audit as records
from audit_transition_fields import audit as fields

def now(): return datetime.datetime.now(datetime.timezone.utc).isoformat()
sha = lambda path: hashlib.sha256(path.read_bytes()).hexdigest()
profiles = [('folia-default-check', 'folia', None, 120), ('folia-reserve20-pilot', 'folia', 20, 120),
            ('paper-reserve20', 'paper', 20, 1800), ('folia-reserve20', 'folia', 20, 1800)]
plan = dict(created_utc=now(), plugin_sha256=sha(WORK / 'frozen/plugin.jar'), profiles=profiles,
            script_hashes=json.loads((WORK / 'script-hashes.json').read_text()),
            reviewer_hashes={p.name: sha(p) for p in (WORK / 'reviewers').glob('*.py')},
            sequence_sha256=sha(Path(__file__)), restart_sha256=sha(WORK / 'restart.mjs'),
            sample_seconds=15, memory_sample_seconds=15, work_interval_seconds=2,
            minimum_long_rounds=360, gate_mib=480, heap_cap_mib=512,
            scope='Latest codec-sharing plugin; explicit G1 reserve20. Shared host, four offline clients, no task-owned concurrent tests/builds/services. Default failures retained; no target hardware or human acceptance.')
with (WORK / 'load-plan.json').open('x') as output: json.dump(plan, output, indent=2); output.write('\n')
state = dict(pid=os.getpid(), started_utc=now(), lifecycle='running', completed=[])
state_path = WORK / 'sequence-state.json'
assert not state_path.exists()
def save(): state_path.write_text(json.dumps(state, indent=2) + '\n')
save()
try:
    for index, (label, kind, reserve, duration) in enumerate(profiles):
        assert sha(WORK / 'frozen/plugin.jar') == plan['plugin_sha256']
        for name, digest in plan['script_hashes'].items(): assert sha(WORK / 'load-scripts' / name) == digest
        state['current'] = label; save()
        command = ['node', str(WORK / 'load-scripts/server_benchmark.mjs'), '--kind', kind, '--workload', 'personal-storage',
                   '--server-jar', '/home/add/StarGenesis/.work/server-artifacts/' + kind + '-1.21.11-' + ('132' if kind == 'paper' else '14') + '.jar',
                   '--runtime-directory', '/home/add/StarGenesis/.work/workshop-final-console-' + kind,
                   '--plugin-jar', str(WORK / 'frozen/plugin.jar'), '--directory', str(WORK / label),
                   '--result', str(WORK / (label + '.json')), '--java', '/usr/lib/jvm/java-21-openjdk-amd64/bin/java',
                   '--port', str(25796 + index), '--duration-seconds', str(duration), '--sample-seconds', '15',
                   '--memory-sample-seconds', '15', '--work-interval-seconds', '2', '--gc-log', '--allow-concurrent-java',
                   '--environment-note', plan['scope'], '--accept-eula']
        if reserve is not None: command += ['--g1-reserve-percent', str(reserve)]
        try: run(label, command)
        except SystemExit: pass  # Keep expected gate failures; runtime failures still abort below.
        raw = json.loads((WORK / (label + '.json')).read_text())
        assert raw['lifecycle'] == 'completed' and not raw.get('error') and not raw.get('cleanup_errors'), raw.get('error')
        assert raw['server_exit']['code'] == 0 and raw['measured_duration_seconds'] >= duration
        review = metrics(raw, (WORK / label / 'benchmark-gc.log').read_text().splitlines(), plan['plugin_sha256'])
        assert review['evidence_consistent'], review['issues']
        persisted = records(WORK / label, raw['workload'])
        persisted['document_transitions'] = fields(WORK / label)
        for suffix, value in [('metrics', review), ('records', persisted)]:
            with (WORK / (label + '-' + suffix + '.json')).open('x') as output:
                json.dump(value, output, ensure_ascii=False, indent=2); output.write('\n')
        state['completed'].append(dict(label=label, passed=raw['passed'], gc_heap_passed=raw['gc_heap_gate']['passed'],
                                       transactions=raw['workload']['transactions'], finished_utc=now()))
        save()
        if reserve is not None:
            assert raw['passed'] and review['all_observed_heap_at_most_480_mib'], 'Tuned profile failed; keep evidence and stop queue'
        if duration == 1800:
            assert review['full_workload_sample_gate_passed'] and raw['workload']['rounds'] >= plan['minimum_long_rounds']
            run(kind + '-restart', ['node', str(WORK / 'restart.mjs'), str(WORK / (label + '.json')),
                                    str(WORK / label), str(WORK / (kind + '-restart.json'))])
    state.update(lifecycle='completed', finished_utc=now()); save()
except BaseException as failure:
    state.update(lifecycle='failed', error=repr(failure), finished_utc=now()); save(); raise
print(json.dumps(state), flush=True)
