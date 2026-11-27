"""Audit builds, durable design commit traces and real-server recovery from archived bytes only."""
import hashlib
import importlib.util
import json
from pathlib import Path
import re
import sys
import xml.etree.ElementTree as ET
sys.dont_write_bytecode = True


def module(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    loaded = importlib.util.module_from_spec(spec); spec.loader.exec_module(loaded)
    return loaded


def audit(manifest):
    assert __debug__, 'Run without Python optimization'
    manifest = Path(manifest).resolve(); record = json.loads(manifest.read_text())
    root = manifest.parent / record['archive_directory']
    assert root.is_dir() and root.resolve().is_relative_to(manifest.parent)
    assert record['source_commit'].startswith('70c823f')
    actual = {str(p.relative_to(root)) for p in root.rglob('*') if p.is_file()}
    assert actual == set(record['files']) and len(actual) == record['file_count']
    for name, digest in record['files'].items():
        path = root / name
        assert path.resolve().is_relative_to(root.resolve()) and not path.is_symlink()
        assert hashlib.sha256(path.read_bytes()).hexdigest() == digest, name
    sys.path.insert(0, str(root))
    native = module('native_design_review', root / 'review_native.py')
    runtime = module('runtime_design_review', root / 'audit_runtime.py')
    native_reports = []
    for version in ['21', '25']:
        build = json.loads((root / ('java' + version) / 'build.json').read_text())
        totals = dict(tests=0, errors=0, failures=0, skipped=0)
        for path in (root / ('java' + version) / 'reports').rglob('TEST-*.xml'):
            suite = ET.parse(path).getroot()
            for key in totals: totals[key] += int(suite.attrib[key])
        assert totals == build['tests'] == dict(tests=1100, errors=0, failures=0, skipped=0)
        assert build['plugin_sha256'] == record['plugins'][version]
        assert '[INFO] BUILD SUCCESS' in (root / ('verify-java' + version + '.log')).read_text()
        node = (root / ('node-java' + version + '.log')).read_text()
        for field, value in [('tests', 135), ('pass', 135), ('fail', 0)]:
            assert re.findall(r'^# ' + field + r' (\d+)$', node, re.M) == [str(value)]
        report = native.review(root / ('syscalls-java' + version), root / 'source')
        assert report == json.loads((root / ('native-java' + version + '-independent-review.json')).read_text())
        assert json.loads((root / ('syscalls-java' + version) / 'result.json').read_text())['plugin_sha256'] == record['plugins'][version]
        native_reports.append(report)
    assert re.search(r'Ran 32 tests in [\d.]+s\s+OK\s*$', (root / 'python.log').read_text())
    assert 'PASS:' in (root / 'boundaries.log').read_text()
    assert 'Tests run: 182, Failures: 0, Errors: 0, Skipped: 0' in (root / 'targeted-java21-01.log').read_text()
    reports = {}
    for name in ['review-paper-02', 'review-folia-01', 'archive-paper-01', 'archive-folia-01']:
        worker = json.loads((root / (name + '-worker.json')).read_text())
        assert worker['exit_code'] == 0 and worker['finished_at']
        raw = json.loads((root / 'review' / name / 'result.json').read_text())
        assert raw['plugin_sha256'] == record['plugins']['21']
        script = 'arena_recovery_smoke.mjs' if name.startswith('review') else 'design_archive_smoke.mjs'
        assert raw['script_sha256'] == record['files']['source/scripts/' + script]
        if name.startswith('review'):
            assert raw['fixture_source_sha256'] == record['files']['source/scripts/fixtures/ArenaRecoveryFixtures.java']
        reports[name] = runtime.audit(root / 'review' / name)
    failed = json.loads((root / 'review/review-paper-01/result.json').read_text())
    assert not failed['passed'] and len(failed['checks']) == 86 and all(failed['checks'].values())
    assert 'Timed out: 已发布竞技规则集 4' in failed['error'] and failed['plugin_sha256'] == record['plugins']['21']
    assert failed['script_sha256'] == record['files']['source/scripts/previous/arena_recovery_smoke.mjs']
    observed = json.loads((root / 'owned-processes.json').read_text())
    assert all(not p['present_at_observation'] for p in observed['processes'])
    return {'passed': True, 'files': len(actual), 'java_tests_each': 1100, 'node_tests_each': 135, 'python_tests': 32,
            'native_cases': sum(v['cases'] for v in native_reports), 'native_decoded_records': sum(v['decoded_records'] for v in native_reports),
            'native_verified_signatures': sum(v['verified_signatures'] for v in native_reports),
            'native_recoveries': sum(v['completed_recoveries'] for v in native_reports),
            'runtime_checks': sum(v['checks'] for v in reports.values()), 'runtime_lifecycles': sum(v['lifecycles'] for v in reports.values()),
            'runtime_review_signatures': sum(len(v['decoded'].get('signed_decisions', {})) for v in reports.values()),
            'runtime_design_signatures': sum(len(v['decoded'].get('signed_artifacts', {})) + v['decoded'].get('package_copy_count', 0) for v in reports.values()),
            'runtime_public_key_snapshots': sum(v['decoded'].get('trust_snapshot_count', 0) for v in reports.values()),
            'runtime_release_paths': sum(len(v['decoded'].get('validated_release_paths', {})) for v in reports.values()),
            'runtime_review_snapshots': sum(v['decoded'].get('review_snapshot_count', 0) for v in reports.values()),
            'runtime_published_snapshots': sum(v['decoded'].get('published_snapshot_count', 0) for v in reports.values()),
            'observed_exited_pids': len(observed['processes'])}


if __name__ == '__main__':
    print(json.dumps(audit(sys.argv[1]), ensure_ascii=False))
