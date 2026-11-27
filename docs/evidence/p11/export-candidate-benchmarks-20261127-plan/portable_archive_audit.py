"""Check the completed benchmark archive from explicit files on any checkout."""
from pathlib import Path
import hashlib
import importlib.util
import json
import sys
sys.dont_write_bytecode = True


def review(path):
    path = Path(path); root = path.with_suffix('')
    summary = json.loads(path.read_text())
    prefix = 'docs/evidence/p11/' + root.name + '/'
    names = set()
    for row in summary['files']:
        assert row['path'].startswith(prefix)
        name = row['path'][len(prefix):]
        p = root / name
        assert p.resolve().is_relative_to(root.resolve()) and name not in names
        names.add(name)
        data = p.read_bytes()
        assert hashlib.sha256(data).hexdigest() == row['sha256'] and len(data) == row['bytes'], name
    assert {str(p.relative_to(root)) for p in root.rglob('*') if p.is_file()} == names
    spec = importlib.util.spec_from_file_location('benchmark_audit', root / 'tools/audit_benchmark_evidence.py')
    auditor = importlib.util.module_from_spec(spec); spec.loader.exec_module(auditor)
    spec = importlib.util.spec_from_file_location('factory_review', root / 'review_factory_state.py')
    factory_review = importlib.util.module_from_spec(spec); spec.loader.exec_module(factory_review)
    inputs = json.loads((root / 'frozen-inputs.json').read_text())
    sequence = json.loads((root / 'sequence.json').read_text())
    for name, digest in json.loads((root / 'analysis-inputs.json').read_text())['files'].items():
        assert hashlib.sha256((root / name).read_bytes()).hexdigest() == digest
    assert sequence['lifecycle'] == 'completed' and sequence['portable_audits_consistent'] is True
    assert summary['plugin_sha256'] == inputs['plugin_sha256'] == sequence['plugin_sha256']
    assert summary['base_commit'] == sequence['base_commit']
    assert summary['source_commit'] == sequence['source_commit'] == inputs['source_commit']
    reference = json.loads((root / 'artifact-reference.json').read_text())
    assert reference['source_commit'] == summary['source_commit']
    assert reference['build']['plugin_sha256'] == summary['plugin_sha256']
    assert reference['evidence_sha256'] == sequence['storage_evidence']['sha256']
    assert summary['storage_evidence'] == sequence['storage_evidence']
    for name, digest in inputs['tools'].items():
        assert hashlib.sha256((root / 'tools' / name).read_bytes()).hexdigest() == digest
    profiles = []
    expected = ['paper-default', 'folia-default', 'paper-reserve20', 'folia-reserve20']
    assert [p['name'] for p in summary['profiles']] == expected
    assert len(sequence['profiles']) == len(expected)
    observed_pids = {sequence['coordinator_pid']}
    for profile, record in zip(summary['profiles'], sequence['profiles']):
        name = profile['name']
        assert name == record['kind'] + '-' + record['profile']
        assert profile['kind'] == record['kind'] and profile['profile'] == record['profile']
        assert profile['command'] == record['command']
        raw = json.loads((root / (name + '.json')).read_text())
        gc = (root / (name + '-gc.log')).read_text().splitlines()
        decoded = auditor.audit(raw, gc, summary['plugin_sha256'])
        stored = json.loads((root / (name + '-audit.json')).read_text())
        assert stored['result_sha256'] == hashlib.sha256((root / (name + '.json')).read_bytes()).hexdigest()
        assert stored['gc_log_sha256'] == hashlib.sha256((root / (name + '-gc.log')).read_bytes()).hexdigest()
        assert decoded == {k: v for k, v in stored.items() if k not in ['result_sha256', 'gc_log_sha256']}
        assert decoded['evidence_consistent'] and profile['audit_consistent'] is True
        assert profile['recorded_passed'] == raw['passed'] == record['passed']
        assert record['exit_code'] == (0 if raw['passed'] else 1) and record['audit_exit_code'] == 0
        assert record['worker_pid'] == raw['worker_pid']
        assert record['server_pid'] == raw['server_process']['pid']
        observed_pids.update([record['worker_pid'], record['server_pid']])
        assert raw['kind'] == record['kind']
        assert raw['benchmark_script_sha256'] == inputs['tools']['server_benchmark.mjs']
        assert decoded['full_workload_checks'] == profile['full_workload_checks']
        assert all(v for k, v in decoded['full_workload_checks'].items() if k != 'periodic_sample_gate')
        assert raw['runtime_environment']['measurement_mode'] == 'shared-host'
        assert raw['requested_duration_seconds'] == 1800
        assert profile['regular_samples'] == len(raw['samples'])
        assert profile['heap_samples'] == decoded['statistics']['heap_used_mib']['count']
        assert profile['periodic_heap_max_mib'] == decoded['statistics']['heap_used_mib']['max']
        assert profile['rss_max_mib'] == decoded['statistics']['rss_mib']['max']
        assert profile['tps_p50'] == decoded['statistics']['tps']['p50']
        tick = decoded['statistics']['tick_duration_p95_ms']
        if not tick['count']:
            tick = decoded['statistics']['tick_duration_mean_ms']
        assert profile['tick_gate_p95_ms'] == tick['p95']
        assert profile['gc_max_mib_rounded'] == decoded['gc']['maximum_before_mib_rounded']
        assert profile['all_observed_heap_at_most_480_mib'] == decoded['all_observed_heap_at_most_480_mib']
        assert 'allow-real-settlement: false' in (root / (name + '-plugin-config.yml')).read_text()
        reserve = [v for v in raw['jvm_arguments'] if v.startswith('-XX:G1ReservePercent=')]
        assert reserve == (['-XX:G1ReservePercent=20'] if profile['profile'] == 'reserve20' else [])
        state = factory_review.review(root / (name + '-factory.checkpoint'),
                                      root / (name + '-roster.checkpoint'), profile['kind'])
        assert state == profile['final_persisted_state']
        profiles.append({'name': name, 'recorded_passed': raw['passed'], 'evidence_consistent': True})
    expected_comparison = {}
    for kind in ['paper', 'folia']:
        matching = [p['final_persisted_state'] for p in summary['profiles'] if p['kind'] == kind]
        assert len(matching) == 2 and matching[0] == matching[1]
        expected_comparison[kind] = {'default_and_reserve20_checkpoints_identical': True,
                                    'default_and_reserve20_rosters_identical': True}
    assert summary['final_persisted_state_comparison'] == expected_comparison
    validation = root / 'factory-review-validation'
    report = json.loads((validation / 'validation.json').read_text())
    assert report['reviewer_sha256'] == hashlib.sha256((root / 'review_factory_state.py').read_bytes()).hexdigest()
    negative_names = ['wrong_state_hash', 'short_workload_with_valid_hash',
                      'extra_credit_with_valid_hash', 'wrong_owner_with_valid_checksum']
    assert [case['case'] for case in report['negative_cases']] == negative_names
    for case in report['negative_cases']:
        decoder = factory_review.roster if case['case'].startswith('wrong_owner') else factory_review.factory
        try:
            decoder((validation / (case['case'] + '.checkpoint')).read_bytes(), 'paper')
        except (AssertionError, ValueError):
            assert case['rejected'] is True
        else:
            raise AssertionError('Altered final factory state was accepted')
    assert summary['cleanup']['all_observed_processes_exited'] is True
    assert summary['cleanup']['pids'] == sorted(observed_pids)
    return {'consistent': True, 'manifest_files': len(names), 'profiles': profiles,
            'final_factory_states_verified': 4, 'organization_rosters_verified': 4,
            'altered_state_fixtures_rejected': len(negative_names),
            'scope': 'Portable numerical and file-integrity review; process-exit records are observations from the original host.'}


if __name__ == '__main__':
    print(json.dumps(review(sys.argv[1]), indent=2))
