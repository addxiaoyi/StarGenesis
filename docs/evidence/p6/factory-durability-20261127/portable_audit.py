"""Verify the archived factory candidate without a JVM, server, credentials or original workspace."""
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
    result = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(result)
    return result


def audit(manifest):
    manifest = Path(manifest).resolve()
    record = json.loads(manifest.read_text())
    root = manifest.parent / record['archive_directory']
    assert root.is_dir() and root.resolve().is_relative_to(manifest.parent)
    assert record['source_commit'].startswith('88468e6')
    actual = {str(p.relative_to(root)) for p in root.rglob('*') if p.is_file()}
    assert actual == set(record['files']) and len(actual) == record['file_count']
    for name, digest in record['files'].items():
        path = root / name
        assert path.resolve().is_relative_to(root.resolve()) and not path.is_symlink()
        assert hashlib.sha256(path.read_bytes()).hexdigest() == digest, name
    native = module('factory_native_review', root / 'review_native.py')
    runtime = module('factory_runtime_review', root / 'review/review_run.py')
    script = root / 'source/scripts/factory_storage_durability_faults.py'
    native_reports = {}
    for version in ['21', '25']:
        build = json.loads((root / ('java' + version) / 'build.json').read_text())
        totals = dict(tests=0, errors=0, failures=0, skipped=0)
        for path in (root / ('java' + version) / 'reports').rglob('TEST-*.xml'):
            suite = ET.parse(path).getroot()
            for key in totals:
                totals[key] += int(suite.attrib[key])
        assert totals == build['tests'] == dict(tests=955, errors=0, failures=0, skipped=0)
        assert build['plugin_sha256'] == record['plugins'][version]
        assert '[INFO] BUILD SUCCESS' in (root / ('verify-java' + version + '.log')).read_text()
        node = (root / ('node-java' + version + '.log')).read_text()
        for field, value in [('tests', 135), ('pass', 135), ('fail', 0)]:
            assert re.findall(r'^# ' + field + r' (\d+)$', node, re.M) == [str(value)]
        native_reports[version] = native.review(root / ('syscalls-java' + version), script)
        assert native_reports[version] == json.loads((root / ('native-java' + version + '-review.json')).read_text())
        assert json.loads((root / ('syscalls-java' + version) / 'result.json').read_text())['plugin_sha256'] == record['plugins'][version]
    python = (root / 'python.log').read_text()
    assert re.search(r'Ran 32 tests in [\d.]+s\s+OK\s*$', python)
    runtime_reports = {}
    for kind in ['paper', 'folia']:
        name = 'factory-' + kind + '-01'
        worker = json.loads((root / (name + '-worker.json')).read_text())
        assert worker['exit_code'] == 0 and worker['finished_at']
        report = runtime.review(root / 'review' / name)
        assert report['passed'] and report['checks'] == 77
        assert report['snapshot_count'] == 59 and report['packet_count'] == 12
        local = json.loads((root / (name + '-independent-review.json')).read_text())
        assert local['passed'] and local['hmac_verified_locally']
        assert report['factory_paths']['final'] == local['factory_paths']['final']
        runtime_reports[kind] = report
    assert runtime_reports['paper']['factory_paths']['final'] == runtime_reports['folia']['factory_paths']['final']
    observed = json.loads((root / 'owned-processes.json').read_text())
    assert all(not p['present_at_observation'] for p in observed['processes'])
    return {'passed': True, 'files': len(actual), 'java_tests_each': 955, 'node_tests_each': 135,
            'python_tests': 32, 'native_cases': sum(v['cases'] for v in native_reports.values()),
            'native_decoded_records': sum(v['records'] for v in native_reports.values()),
            'restart_checks': sum(v['restarts'] for v in native_reports.values()),
            'runtime_checks': sum(v['checks'] for v in runtime_reports.values()),
            'runtime_snapshots': sum(v['snapshot_count'] for v in runtime_reports.values()),
            'runtime_packets': sum(v['packet_count'] for v in runtime_reports.values()),
            'observed_exited_pids': len(observed['processes'])}


if __name__ == '__main__':
    print(json.dumps(audit(sys.argv[1]), ensure_ascii=False))
