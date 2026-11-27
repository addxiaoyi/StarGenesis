"""Audit archived settlement build, syscall, binary recovery and local runtime evidence."""
import hashlib
import json
from pathlib import Path
import re
import sys
import xml.etree.ElementTree as ET
sys.dont_write_bytecode = True


def audit(manifest):
    assert __debug__, 'Run without Python optimization'
    manifest = Path(manifest).resolve(); record = json.loads(manifest.read_text())
    root = manifest.parent / record['archive_directory']
    assert root.is_dir() and root.resolve().is_relative_to(manifest.parent)
    assert record['source_commit'].startswith('517c602')
    actual = {str(p.relative_to(root)) for p in root.rglob('*') if p.is_file()}
    assert actual == set(record['files']) and len(actual) == record['file_count']
    for name, digest in record['files'].items():
        path = root / name
        assert path.resolve().is_relative_to(root.resolve()) and not path.is_symlink()
        assert hashlib.sha256(path.read_bytes()).hexdigest() == digest, name
    sys.path.insert(0, str(root))
    import review_native
    import review_runtime
    native_reports = []
    for version in ['21', '25']:
        build = json.loads((root / ('java' + version) / 'build.json').read_text())
        totals = dict(tests=0, errors=0, failures=0, skipped=0)
        for path in (root / ('java' + version) / 'reports').rglob('TEST-*.xml'):
            suite = ET.parse(path).getroot()
            for key in totals: totals[key] += int(suite.attrib[key])
        assert totals == build['tests'] == dict(tests=1132, errors=0, failures=0, skipped=0)
        assert build['plugin_sha256'] == record['plugins'][version]
        assert '[INFO] BUILD SUCCESS' in (root / ('verify-java' + version + '.log')).read_text()
        node = (root / ('node-java' + version + '.log')).read_text()
        for field, value in [('tests', 135), ('pass', 135), ('fail', 0)]:
            assert re.findall(r'^# ' + field + r' (\d+)$', node, re.M) == [str(value)]
        report = review_native.review(root / ('syscalls-java' + version), root / 'source')
        assert report == json.loads((root / ('native-java' + version + '-independent-review.json')).read_text())
        assert json.loads((root / ('syscalls-java' + version) / 'result.json').read_text())['plugin_sha256'] == record['plugins'][version]
        native_reports.append(report)
    assert re.search(r'Ran 32 tests in [\d.]+s\s+OK\s*$', (root / 'python.log').read_text())
    assert 'PASS:' in (root / 'boundaries.log').read_text()
    targeted = (root / 'targeted-java21-01.log').read_text()
    for count in [15, 65]: assert f'Tests run: {count}, Failures: 0, Errors: 0, Skipped: 0' in targeted
    reports = []
    for name in ['settlement-paper-01', 'settlement-folia-01']:
        worker = json.loads((root / (name + '-worker.json')).read_text())
        assert worker['exit_code'] == 0 and worker['finished_at']
        raw = json.loads((root / 'review' / name / 'result.json').read_text())
        assert raw['plugin_sha256'] == record['plugins']['21']
        assert raw['sdk_sha256'] == json.loads((root / 'java21/build.json').read_text())['sdk_sha256']
        assert raw['script_sha256'] == worker['script_sha256'] == record['files']['source/scripts/settlement_recovery_smoke.mjs']
        for file, digest in raw['fixture_sources'].items():
            assert digest == record['files']['source/scripts/fixtures/settlement-observer/' + file]
        report = json.loads(json.dumps(review_runtime.review(root / 'review' / name)))
        assert report == json.loads((root / 'review' / name / 'independent-review.json').read_text())
        reports.append(report)
    assert reports[0]['decoded']['final_sagas'] == reports[1]['decoded']['final_sagas']
    prior = json.loads((root / 'previous/native-java21-attempt-01.json').read_text())
    current = json.loads((root / 'syscalls-java21/result.json').read_text())
    assert not prior['passed'] and len(prior['cases']) == 11 and all(c['passed'] for c in prior['cases'])
    assert prior['cases'] == current['cases'][:11] and prior['commands'] == current['commands'][:len(prior['commands'])]
    assert prior['script_sha256'] == record['files']['previous/settlement_storage_durability_faults_v1.py']
    observed = json.loads((root / 'owned-processes.json').read_text())
    assert all(not p['present_at_observation'] for p in observed['processes'])
    return {'passed': True, 'files': len(actual), 'java_tests_each': 1132, 'node_tests_each': 135, 'python_tests': 32,
            'targeted_tests': 80, 'native_cases': sum(v['cases'] for v in native_reports),
            'native_sagas': sum(v['decoded_sagas'] for v in native_reports),
            'native_decisions': sum(v['decoded_decisions'] for v in native_reports),
            'native_synthetic_receipts': sum(v['synthetic_receipts'] for v in native_reports),
            'native_recoveries': sum(v['recoveries'] for v in native_reports),
            'runtime_checks': sum(v['checks'] for v in reports), 'runtime_lifecycles': sum(v['lifecycles'] for v in reports),
            'runtime_sagas': sum(v['decoded']['sagas'] for v in reports),
            'runtime_decisions': sum(v['decoded']['decisions'] for v in reports),
            'observed_exited_pids': len(observed['processes'])}


if __name__ == '__main__':
    print(json.dumps(audit(sys.argv[1]), ensure_ascii=False))
