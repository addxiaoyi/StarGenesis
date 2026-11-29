"""Portable verification of the frozen six-domain benchmark and restoration evidence."""
import hashlib
import json
import re
from pathlib import Path
import sys
import tarfile
import tempfile
import xml.etree.ElementTree as ET

sys.dont_write_bytecode = True
base = Path(sys.argv[1]).resolve()
sys.path.insert(0, str(base / 'load-scripts'))
sys.path.insert(0, str(base / 'reviewers'))
from audit_benchmark_evidence import audit as audit_metrics, distribution
from audit_personal_records import audit as audit_records
from audit_transition_fields import audit as audit_fields

sha = lambda raw: hashlib.sha256(raw).hexdigest()
obj = lambda name: json.loads((base / name).read_text())
manifest = obj('manifest.json')
for name, info in manifest.items():
    path = base / name
    assert path.resolve().is_relative_to(base) and not path.is_symlink()
    raw = path.read_bytes()
    assert info == dict(bytes=len(raw), sha256=sha(raw)), name
assert {str(p.relative_to(base)) for p in base.rglob('*') if p.is_file()} == set(manifest) | {'manifest.json'}

plan, artifact = obj('load-plan.json'), obj('artifact.json')
assert artifact['sha256'] == plan['plugin_sha256'] == '1b5bc2e7efe326b8d5aefb8fc651d73aaf6e237f9392ec06bed050ba78d985c6'
assert artifact['source_commit'] == plan['source_commit'] == '45e9c0771b61f5e8fe73db045fe2d76d8d23caae'
assert plan['duration_seconds'] == 1800 and plan['minimum_rounds'] == 360
assert plan['sample_seconds'] == plan['memory_sample_seconds'] == 15 and plan['work_interval_seconds'] == 2
assert sha((base / 'sequence.py').read_bytes()) == plan['sequence_sha256']
for folder, hashes in [('load-scripts', plan['script_hashes']), ('reviewers', plan['reviewer_hashes'])]:
    for name, digest in hashes.items():
        assert sha((base / folder / name).read_bytes()) == digest, name
with tarfile.open(base / 'source.tar.gz') as archive:
    source = {m.name: archive.extractfile(m).read() for m in archive.getmembers() if m.isfile()}
hashes = obj('source-hashes.json'); assert len(hashes) == 399
assert set(source) == set(hashes)
for name, digest in hashes.items():
    assert sha(source[name]) == digest, name
for name in ['server_benchmark.mjs', 'personal_storage_benchmark.mjs', 'personal_storage_benchmark.test.mjs',
             'audit_benchmark_evidence.py', 'test_audit_benchmark_evidence.py']:
    assert (base / 'source-tools/scripts' / name).read_bytes() == (base / 'load-scripts' / name).read_bytes()

assert obj('sequence-state.json')['lifecycle'] == 'completed'
for name in ['long-sequence', 'recovery-sequence-v2', 'validation-sequence-v2', 'frozen-node-tests', 'harness-final', 'reviewer-negatives',
             'pilot03-record-audit', 'pilot03-metric-audit', 'pilot03-field-transitions']:
    assert obj(name + '-command.json')['exit_code'] == 0, name
assert '# tests 29\n' in (base / 'frozen-node-tests.log').read_text()
assert '# fail 0\n' in (base / 'frozen-node-tests.log').read_text()
assert 'Ran 9 tests' in (base / 'harness-final.log').read_text()
negative = json.loads((base / 'reviewer-negatives.log').read_text())
assert negative['passed'] and len(negative['checks']) == 7
assert set(negative['checks'].values()) == {'rejected'}
for index in [1, 2]:
    label = f'pilot0{index}-paper'
    assert obj(label + '-command.json')['exit_code'] == 1
    raw = obj(label + '.json')
    assert raw['error'] and raw['passed'] is False and raw['server_exit']['code'] == 0
assert obj('pilot03-paper-command.json')['exit_code'] == 0
for name in ['recovery-sequence', 'validation-sequence']:
    assert obj(name + '-command.json')['exit_code'] == -15
build = obj('build.json')
assert build['junit'] == dict(tests=1483, failures=0, errors=0, skipped=0, suites=142)
assert build['entries_identical'] and build['measured_sha256'] == artifact['sha256']
with tarfile.open(base / 'java21-reports.tar.gz') as archive:
    suites = [ET.fromstring(archive.extractfile(m).read()) for m in archive if m.isfile()]
assert len(suites) == 142
assert {key: sum(int(suite.get(key, 0)) for suite in suites) for key in ['tests', 'failures', 'errors', 'skipped']} == {
    key: build['junit'][key] for key in ['tests', 'failures', 'errors', 'skipped']}
for name in ['java21-verify', 'node-support', 'python-support', 'module-boundaries', 'git-whitespace', 'heap-plot']:
    assert obj(name + '-command.json')['exit_code'] == 0
assert 'BUILD SUCCESS' in (base / 'java21-verify.log').read_text()
assert '# tests 52\n' in (base / 'node-support.log').read_text() and '# fail 0\n' in (base / 'node-support.log').read_text()
assert 'Ran 33 tests' in (base / 'python-support.log').read_text() and '\nOK\n' in (base / 'python-support.log').read_text()

reports, transaction_records = {}, {}
with tempfile.TemporaryDirectory(prefix='stargenesis-personal-audit-') as temp:
    root = Path(temp)
    inventory = obj('runtime-files.json')
    with tarfile.open(base / 'runtime.tar.gz') as archive:
        members = archive.getmembers()
        assert len({m.name for m in members}) == len(members)
        assert set(m.name for m in members) == set(inventory)
        for member in members:
            path = root / member.name
            assert member.isfile() and path.resolve().is_relative_to(root)
            raw = archive.extractfile(member).read()
            assert inventory[member.name] == dict(bytes=len(raw), sha256=sha(raw))
            path.parent.mkdir(parents=True, exist_ok=True); path.write_bytes(raw)
    for label in ['pilot03-paper', 'paper-default', 'folia-default']:
        raw, directory = obj(label + '.json'), root / label
        script_folder = 'pilot03-scripts' if label == 'pilot03-paper' else 'load-scripts'
        assert raw['benchmark_script_sha256'] == sha((base / script_folder / 'server_benchmark.mjs').read_bytes())
        assert raw['personal_workload_script_sha256'] == sha((base / script_folder / 'personal_storage_benchmark.mjs').read_bytes())
        assert raw['g1_reserve_percent'] is None and raw['runtime_environment']['measurement_mode'] == 'shared-host'
        assert raw['server_exit']['code'] == 0 and raw['server_exit']['signal'] is None
        assert not raw.get('error') and not raw.get('cleanup_errors')
        config = (directory / 'plugins/StarGenesis/config.yml').read_text()
        log = (directory / 'benchmark-server.log').read_text()
        assert 'allow-real-settlement: false' in config and 'real-settlement=disabled' in log
        assert 'StarGenesis stopped cleanly' in log
        assert json.loads((directory / 'ops.json').read_text()) == []
        metrics = audit_metrics(raw, (directory / 'benchmark-gc.log').read_text().splitlines(), artifact['sha256'])
        assert metrics['evidence_consistent'], metrics['issues']
        records = audit_records(directory, raw['workload'])
        document_transitions = audit_fields(directory)
        assert document_transitions == sum(records['domains'][d] for d in ['program', 'blueprint', 'arena'])
        assert records['record_bytes'] == raw['workload']['record_bytes']
        if label != 'pilot03-paper':
            assert records['rounds'] >= 360 and raw['requested_duration_seconds'] == 1800
            assert metrics == obj(label + '-metrics.json')
            assert records == obj(label + '-records.json')
            expected_exit = 0 if raw['passed'] else 1
            assert obj(label + '-command.json')['exit_code'] == expected_exit
            domain_counts = records['domains']
            assert raw['workload']['command_count'] == 24 + records['transactions'] + domain_counts['program']
            assert raw['workload']['total_client_commands'] == raw['workload']['command_count']
            assert raw['workload']['actions'] == 40 + sum(domain_counts[d] * multiplier for d, multiplier in
                                                       [('program', 2), ('blueprint', 3), ('arena', 3),
                                                        ('laboratory', 1), ('ecology', 1), ('protocol-chips', 1)])
            transaction_rows = [json.loads(line) for line in (directory / 'personal-transactions.jsonl').read_text().splitlines()]
            transaction_records[label] = {(row['owner'], row['domain'], row['ordinal']): row['after']['sha256']
                                          for row in transaction_rows if row['stage'] == 'transaction'}
            recovery = obj(raw['kind'] + '-restart.json')
            assert recovery['source_sha256'] == sha((base / (label + '.json')).read_bytes())
            assert recovery['plugin_sha256'] == artifact['sha256']
            assert recovery['script_sha256'] == obj('recovery-plan.json')['script_sha256'] == sha((base / 'restart.mjs').read_bytes())
            assert recovery['lifecycle'] == 'completed' and recovery['passed'] and not recovery.get('error')
            assert not recovery['cleanup_errors'] and recovery['server_exit'] == dict(code=0, signal=None)
            assert len(recovery['views']) == 24
            last_views = {(row['owner'], row['domain']): row['view'] for row in transaction_rows if 'view' in row}
            assert {(row['owner'], row['domain']) for row in recovery['views']} == set(last_views)
            for row in recovery['views']:
                def stable(view):
                    return [re.sub(r'能力 \[([A-Z_, ]+)\]', lambda m: '能力 [' + ', '.join(sorted(m[1].split(', '))) + ']', text)
                            for text in view]
                assert stable(row['view']) == stable(last_views[row['owner'], row['domain']])
            assert all(client['events'] == [{'event': 'end', 'reason': 'benchmark complete'}]
                       for client in recovery['clients'].values())
            assert obj(raw['kind'] + '-restart-command.json')['exit_code'] == 0
            restart_log = (base / (raw['kind'] + '-restart-server.log')).read_text()
            assert 'real-settlement=disabled' in restart_log and 'StarGenesis stopped cleanly' in restart_log
        reports[label] = dict(transactions=records['transactions'], rounds=records['rounds'],
                              document_transitions=document_transitions,
                              checkpoints=records['checkpoints'], final_records=records['final_records'],
                              latency_ms=distribution(records['latency_ms']), periodic_pass=metrics['recorded_run_passed'],
                              all_observed_heap_pass=metrics['all_observed_heap_at_most_480_mib'],
                              heap_peak_mib=metrics['statistics']['heap_used_mib']['max'],
                              gc_peak_mib=metrics['gc']['maximum_before_mib_rounded'],
                              tps_p50=metrics['statistics']['tps']['p50'],
                              tick_p95=metrics['performance_gate']['checks']['tick_duration_p95_ms'],
                              rss_peak_mib=metrics['statistics']['rss_mib']['max'])

common = set(transaction_records['paper-default']) & set(transaction_records['folia-default'])
assert len(common) >= 1440
for key in common:
    assert transaction_records['paper-default'][key] == transaction_records['folia-default'][key], key
processes = obj('processes.json')
assert all(row['exited'] is True for row in processes)
print(json.dumps(dict(evidence_consistent=True, files=len(manifest), runtime_files=len(inventory),
                     artifact_sha256=artifact['sha256'], profiles=reports, common_transactions_identical=len(common),
                     restart_records_verified=48, recorded_processes_exited=len(processes),
                     scope='Frozen shared-host offline clients; no human, machine power-loss or target-hardware acceptance.'),
                 ensure_ascii=False, indent=2))
