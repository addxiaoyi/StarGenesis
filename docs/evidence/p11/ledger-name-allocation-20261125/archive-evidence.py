from pathlib import Path
import datetime
import hashlib
import json
import shutil
import subprocess
import zipfile

root = Path('/home/add/stargenesis')
work = root / '.work'
out = root / 'docs/evidence/p11/ledger-name-allocation-20261125'
assert not out.exists() and not out.with_suffix('.json').exists()
sha = lambda path: hashlib.sha256(path.read_bytes()).hexdigest()
runs = {}
for name, prefix in [('before', 'p11-allocation-paper-20261125'),
                     ('after', 'p11-allocation-paper-after-20261125')]:
    raw = json.loads((work / f'{prefix}.json').read_text())
    analysis = json.loads((work / f'{prefix}-full-stack-analysis.json').read_text())
    meta = json.loads((work / f'{prefix}-metadata.json').read_text())
    assert raw['lifecycle'] == 'completed' and raw['server_exit']['code'] == 0
    assert not raw.get('error') and not raw['cleanup_errors']
    assert all(not Path('/proc', str(pid)).exists() for pid in [raw['worker_pid'], raw['server_process']['pid']])
    assert analysis['plugin_sha256'] == meta['plugin_sha256'] == raw['plugin_jar_sha256']
    assert analysis['jfr_sha256'] == sha(Path(meta['recording']))
    runs[name] = dict(prefix=prefix, raw=raw, analysis=analysis, metadata=meta)

same_fields = ['requested_duration_seconds', 'sample_interval_seconds', 'work_interval_seconds',
               'advance_steps_per_write', 'memory_sample_interval_seconds', 'g1_reserve_percent',
               'jvm_arguments', 'server_jar_sha256', 'backend_jar_sha256', 'benchmark_script_sha256',
               'java', 'workload', 'measured_duration_seconds']
for field in same_fields:
    assert runs['before']['raw'][field] == runs['after']['raw'][field], field
assert runs['before']['metadata']['profile_sha256'] == runs['after']['metadata']['profile_sha256']
assert sha(root / 'scripts/server_benchmark.mjs') == runs['before']['raw']['benchmark_script_sha256']
assert sha(work / 'p11-ledger-names-java21.jar') == runs['after']['raw']['plugin_jar_sha256']
assert sha(root / 'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar') == runs['after']['raw']['plugin_jar_sha256']

out.mkdir()
def copy(source, name):
    shutil.copy2(source, out / name)

for name, run in runs.items():
    prefix = run['prefix']
    for suffix, target in [('.json', '.json'), ('-metadata.json', '-metadata.json'),
                           ('-full-stack-analysis.json', '-analysis.json'),
                           ('-full-stack-allocations.csv.gz', '-allocations.csv.gz')]:
        copy(work / f'{prefix}{suffix}', f'{name}{target}')
    copy(work / f'{prefix}-launcher/java', f'{name}-java-launcher.sh')
    copy(Path(run['raw']['server_log']), f'{name}-server.log')
    copy(Path(run['raw']['gc_log']), f'{name}-gc.log')
    command = ['python3', 'scripts/audit_benchmark_evidence.py', '--result', str(out / f'{name}.json'),
               '--gc-log', str(out / f'{name}-gc.log'), '--expected-plugin-sha256', run['raw']['plugin_jar_sha256'],
               '--output', str(out / f'{name}-benchmark-audit.json')]
    subprocess.run(command, cwd=root, check=True)
    subprocess.run(['python3', str(work / 'audit_allocation_csv_20261125.py'),
                    '--csv', str(out / f'{name}-allocations.csv.gz'), '--analysis', str(out / f'{name}-analysis.json'),
                    '--result', str(out / f'{name}.json'), '--output', str(out / f'{name}-allocation-audit.json')], check=True)

for source, name in [
    (work / 'p11-allocation-paper-20261125.jfc', 'allocation-profile.jfc'),
    (work / 'analyze_allocations_20261125.py', 'initial-failed-analyzer.py'),
    (work / 'analyze_allocations_full_stack_20261125.py', 'analyze-profile.py'),
    (work / 'audit_allocation_csv_20261125.py', 'audit-allocation-csv.py'),
    (work / 'p11-allocation-auditor-check-20261125.json', 'allocation-auditor-check.json'),
    (work / 'p11-allocation-analysis-correction-20261125.json', 'analysis-correction.json'),
    (work / 'verify_ledger_names_20261125.py', 'verify-builds.py'),
    (work / 'run_p11_ledger_names_benchmarks.py', 'long-benchmark-sequence.py'),
    (work / 'p11-ledger-names-tools/archive_benchmarks.py', 'long-benchmark-archiver.py'),
    (work / 'p11-ledger-names-targeted-20261125.log', 'targeted-tests.log'),
    (work / 'p11-ledger-names-jar-diff-20261125.json', 'jar-entry-diff.json'),
    (root / 'scripts/server_benchmark.mjs', 'benchmark-script.mjs'),
    (root / 'scripts/audit_benchmark_evidence.py', 'audit-benchmark-evidence.py'),
    (root / 'stargenesis-sim/src/main/java/dev/stargenesis/sim/ConservingResourceLedger.java', 'ConservingResourceLedger.java'),
    (root / 'stargenesis-sim/src/test/java/dev/stargenesis/sim/SimulationContractsTest.java', 'SimulationContractsTest.java'),
    (Path(__file__), 'archive-evidence.py')]:
    copy(source, name)
builds = {}
for jdk in [21, 25]:
    prefix = f'p11-ledger-names-java{jdk}-20261125'
    build = json.loads((work / f'{prefix}.json').read_text())
    assert build['counts'] == dict(tests=454, failures=0, errors=0, skipped=0)
    assert build['signing_checks'] == 28 and build['signing_exit_code'] == 0
    assert sha(work / f'p11-ledger-names-java{jdk}.jar') == build['plugin_sha256']
    builds[str(jdk)] = build
    for suffix in ['.json', '-verify.log', '-signing.log']:
        copy(work / f'{prefix}{suffix}', f'java{jdk}{suffix}')
    with zipfile.ZipFile(work / f'p8-input-java{jdk}.jar') as old, zipfile.ZipFile(work / f'p11-ledger-names-java{jdk}.jar') as new:
        assert set(old.namelist()) == set(new.namelist())
        assert [p for p in old.namelist() if old.read(p) != new.read(p)] == ['dev/stargenesis/sim/ConservingResourceLedger.class']

before, after = [runs[name]['analysis'] for name in ['before', 'after']]
observations = {}
for field in ['sample_count', 'sampled_weight_bytes', 'sampled_plugin_frame_weight_bytes',
              'ledger_name_validation_weight_bytes', 'sampled_heap_max_mib']:
    observations[field] = {'before': before[field], 'after': after[field],
                           'relative_change': (after[field] - before[field]) / before[field] if before[field] else None}
report = {
    'recorded_at': datetime.datetime.now(datetime.timezone.utc).isoformat(),
    'change': 'Replace repeated ledger identifier regex compilation with equivalent bounded ASCII validation. No storage grammar or transfer semantics change.',
    'scope': 'One sequential pair of five-minute shared-host Paper JFR diagnostics. Four offline clients, 150 advances, 15000 simulation ticks and 600 status requests in each run. Background workloads differ. JFR weights are sampling estimates, not exact allocations or retained heap; no isolated comparison, 30-minute acceptance, leak-freedom or general performance-gain claim.',
    'builds': builds,
    'before_plugin_sha256': before['plugin_sha256'], 'after_plugin_sha256': after['plugin_sha256'],
    'matched_configuration_fields': same_fields, 'jfr_profile_sha256': before['profile_sha256'],
    'printed_stack_depth': 128,
    'analysis_notes': 'Original analyzer expected 120 advances incorrectly and stopped before producing a summary. Its source and correction are preserved. Final extraction prints up to 128 frames; the jfr print default of five frames omits deeper plugin callers. Only the final full-stack extraction is used for this comparison.',
    'observations': observations,
    'raw_recording_policy': 'Original .jfr recordings and full JFR JSON stay in local .work. Archive retains their hashes plus selected allocation fields and method names, with an independent portable CSV audit.',
    'runtime_checks': {},
    'overlap': 'Before: frozen P9 Paper reserve20 benchmark, unrelated Minecraft services and later Maven/signing checks. After: frozen P9 Folia reserve20 benchmark and unrelated Minecraft services. Other host activity can influence observations.',
    'base_commit': subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=root, text=True).strip(),
}
for name, run in runs.items():
    audit = json.loads((out / f'{name}-benchmark-audit.json').read_text())
    report['runtime_checks'][name] = {
        'normal_exit': True, 'owned_processes_confirmed_exited': run['analysis']['owned_processes_confirmed_exited'],
        'periodic_gate_passed': audit['recorded_run_passed'],
        'full_workload_sample_gate_passed': audit['full_workload_sample_gate_passed'],
        'all_observed_heap_at_most_480_mib': audit['all_observed_heap_at_most_480_mib'],
        'maximum_before_gc_mib_rounded': audit['gc']['maximum_before_mib_rounded'],
    }
report['files'] = [{'path': str(p.relative_to(root)), 'bytes': p.stat().st_size, 'sha256': sha(p)}
                   for p in sorted(out.iterdir()) if p.is_file()]
out.with_suffix('.json').write_text(json.dumps(report, indent=2) + '\n')
print(json.dumps({'archive': str(out.relative_to(root)), 'files': len(report['files']),
                  'observations': observations, 'runtime_checks': report['runtime_checks']}, indent=2))
