"""Archive the four completed measurements and their unchanged pass/fail outcomes."""
from datetime import datetime, timezone
from pathlib import Path
import hashlib
import importlib.util
import json
import shutil
import sys
sys.dont_write_bytecode = True

WORK = Path(__file__).resolve().parent
REPO = WORK.parent.parent
DEST = REPO / 'docs/evidence/p11/export-candidate-benchmarks-20261127'
state = json.loads((WORK / 'sequence.json').read_text())
assert state['lifecycle'] == 'completed' and state['portable_audits_consistent']
assert not Path('/proc', str(state['coordinator_pid'])).exists()
assert len(state['profiles']) == 4
assert not DEST.exists(), 'Use a fresh destination'
sha = lambda p: hashlib.sha256(p.read_bytes()).hexdigest()
from verify_inputs import verify
verify()
assert sha(WORK / 'java21.jar') == state['plugin_sha256']
inputs = json.loads((WORK / 'frozen-inputs.json').read_text())
for name, digest in inputs['tools'].items():
    assert sha(WORK / 'tools' / name) == digest
spec = importlib.util.spec_from_file_location('benchmark_audit', WORK / 'tools/audit_benchmark_evidence.py')
auditor = importlib.util.module_from_spec(spec); spec.loader.exec_module(auditor)
spec = importlib.util.spec_from_file_location('factory_review', WORK / 'review_factory_state.py')
factory_review = importlib.util.module_from_spec(spec); spec.loader.exec_module(factory_review)
DEST.mkdir(parents=True)


def copy(source, name):
    target = DEST / name
    target.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(source, target)


for name in ['frozen-inputs.json', 'sequence.json', 'run_sequence.py', 'archive_completed.py',
             'portable_archive_audit.py', 'review_factory_state.py', 'analysis-inputs.json',
             'relocate_archive.py', 'run_after_previous.py', 'verify_inputs.py', 'queue.json', 'artifact-reference.json', 'preflight.json']:
    copy(WORK / name, name)
for path in (WORK / 'tools').iterdir():
    if path.is_file():
        copy(path, 'tools/' + path.name)
for path in (WORK / 'overlap').glob('*.json'):
    copy(path, 'overlap/' + path.name)
for path in (WORK / 'factory-review-validation').iterdir():
    if path.is_file():
        copy(path, 'factory-review-validation/' + path.name)
profiles = []
observed_pids = {state['coordinator_pid']}
for record in state['profiles']:
    name = record['kind'] + '-' + record['profile']
    raw_path = WORK / (name + '.json')
    raw = json.loads(raw_path.read_text())
    gc_path = WORK / name / 'benchmark-gc.log'
    recomputed = auditor.audit(raw, gc_path.read_text().splitlines(), state['plugin_sha256'])
    saved = json.loads((WORK / (name + '-audit.json')).read_text())
    assert recomputed == {k: v for k, v in saved.items() if k not in ['result_sha256', 'gc_log_sha256']}
    assert saved['result_sha256'] == sha(raw_path) and saved['gc_log_sha256'] == sha(gc_path)
    assert saved['evidence_consistent']
    assert all(value for key, value in saved['full_workload_checks'].items() if key != 'periodic_sample_gate')
    assert raw['passed'] == record['passed'] == saved['recorded_run_passed']
    observed_pids.update([record['worker_pid'], raw['server_process']['pid']])
    assert raw['benchmark_script_sha256'] == inputs['tools']['server_benchmark.mjs']
    config = WORK / name / 'plugins/StarGenesis/config.yml'
    assert 'allow-real-settlement: false' in config.read_text()
    for suffix in ['.json', '-worker.log', '-audit.json', '-audit.log']:
        copy(WORK / (name + suffix), name + suffix)
    for relative, target in [('benchmark-server.log', '-server.log'), ('benchmark-gc.log', '-gc.log'),
                             ('plugins/StarGenesis/config.yml', '-plugin-config.yml'),
                             ('config/paper-global.yml', '-paper-global.yml'),
                             ('server.properties', '-server.properties')]:
        copy(WORK / name / relative, name + target)
    if record['kind'] == 'folia':
        copy(WORK / name / 'config/folia-global.yml', name + '-folia-global.yml')
    copy(WORK / name / 'plugins/StarGenesis/factory-v1.checkpoint', name + '-factory.checkpoint')
    copy(WORK / name / 'plugins/StarGenesis/factory-organization-v1.checkpoint', name + '-roster.checkpoint')
    final_state = factory_review.review(DEST / (name + '-factory.checkpoint'),
                                       DEST / (name + '-roster.checkpoint'), record['kind'])
    tick = saved['statistics']['tick_duration_p95_ms']
    if not tick['count']:
        tick = saved['statistics']['tick_duration_mean_ms']
    profiles.append({'name': name, 'kind': record['kind'], 'profile': record['profile'],
                     'recorded_passed': raw['passed'], 'audit_consistent': True,
                     'all_observed_heap_at_most_480_mib': saved['all_observed_heap_at_most_480_mib'],
                     'regular_samples': len(raw['samples']),
                     'heap_samples': saved['statistics']['heap_used_mib']['count'],
                     'periodic_heap_max_mib': saved['statistics']['heap_used_mib']['max'],
                     'gc_max_mib_rounded': saved['gc']['maximum_before_mib_rounded'],
                     'rss_max_mib': saved['statistics']['rss_mib']['max'],
                     'tps_p50': saved['statistics']['tps']['p50'], 'tick_gate_p95_ms': tick['p95'],
                     'full_workload_checks': saved['full_workload_checks'], 'command': record['command'],
                     'final_persisted_state': final_state})
assert all(not Path('/proc', str(pid)).exists() for pid in observed_pids)
state_comparison = {}
for kind in ['paper', 'folia']:
    matching = [p['final_persisted_state'] for p in profiles if p['kind'] == kind]
    assert len(matching) == 2 and matching[0] == matching[1]
    state_comparison[kind] = {'default_and_reserve20_checkpoints_identical': True,
                              'default_and_reserve20_rosters_identical': True}
# Preserve an exportable figure using the original observations and unchanged gate.
import matplotlib
matplotlib.use('Agg')
import matplotlib.pyplot as plt
figure, axes = plt.subplots(4, 1, figsize=(10, 11), sharex=True, sharey=True)
for axis, profile in zip(axes, profiles):
    name = profile['name']
    raw = json.loads((DEST / (name + '.json')).read_text())
    decoded = json.loads((DEST / (name + '-audit.json')).read_text())
    samples = [row for row in raw['samples'] if row.get('heap_used_bytes') is not None]
    events = decoded['gc']['events']
    axis.plot([row['elapsed_seconds'] / 60 for row in samples],
              [row['heap_used_bytes'] / 2**20 for row in samples], '.-', color='#1769aa',
              label='Periodic heap observations')
    axis.scatter([row['elapsed_seconds'] / 60 for row in events],
                 [row['before_mib_rounded'] for row in events], s=10, alpha=.4,
                 color='#777777', label='Before GC (rounded MiB)')
    axis.axhline(480, color='#b52b35', linestyle='--', label='480 MiB periodic gate')
    axis.set_title(name + (' / recorded pass' if profile['recorded_passed'] else ' / recorded failure'), loc='left')
    axis.set_xlim(0, 30)
    axis.set_ylabel('Heap (MiB)'); axis.grid(alpha=.2); axis.legend(fontsize=8, loc='lower right')
axes[-1].set_xlabel('Elapsed workload (minutes)')
figure.suptitle('Export durability candidate / shared host / sequential profiles', fontsize=12)
figure.tight_layout()
figure.savefig(DEST / 'heap-observations.png', dpi=150)
figure.savefig(DEST / 'heap-observations.svg')
plt.close(figure)
summary = {'phase': 'P11 export durability candidate shared-host measurements', 'checked_at': datetime.now(timezone.utc).isoformat(),
           'base_commit': state['base_commit'], 'source_commit': state['source_commit'], 'plugin_sha256': state['plugin_sha256'],
           'frozen_plugin_unchanged': True, 'profiles': profiles,
           'final_persisted_state_comparison': state_comparison,
           'cleanup': {'all_observed_processes_exited': True, 'pids': sorted(observed_pids)},
           'storage_evidence': state['storage_evidence'],
           'scope': state['scope'],
           'limitations': ['Shared host and offline factory workload only; no target-hardware, isolation, human usability or physical power-loss acceptance.',
                          'Paper reports tick P95 windows; Folia reports regional mean MSPT, so these are not directly comparable tick distributions.',
                          'The unchanged 480 MiB periodic heap gate and rounded pre-GC observations are reported separately; tuned results never overwrite default outcomes.',
                          'The four factory clients advance an idle factory with no orders, transfers or station jobs to 72000 ticks, then continue status queries through the full 30 minutes; this does not load all plugin systems simultaneously.',
                          'The independent factory decoder verifies final persisted state, roster, canonical hash and unchanged initial balances; it does not replay intermediate commands or checkpoints.',
                          'Other services/development workloads are recorded by the runtime process monitor and supplemental overlap records. Short process inventory intervals are not an exhaustive host activity trace.',
                          'These measurements bind the bd88108 export durability artifact; idle factory load does not measure export writes, maximum settlement journal reads or real provider latency.',
                          'No real settlement or formal release.']}
summary['files'] = [{'path': str(p.relative_to(REPO)), 'sha256': sha(p), 'bytes': p.stat().st_size}
                    for p in sorted(DEST.rglob('*')) if p.is_file()]
DEST.with_suffix('.json').write_text(json.dumps(summary, indent=2) + '\n')
print(json.dumps({'manifest_files': len(summary['files']), 'profiles': profiles}, indent=2))
