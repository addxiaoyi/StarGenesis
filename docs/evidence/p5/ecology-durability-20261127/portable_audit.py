"""Read-only audit of the archived ecology build, syscall traces and real server recovery."""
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
    value = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(value)
    return value


def audit(manifest):
    manifest = Path(manifest).resolve()
    record = json.loads(manifest.read_text())
    root = manifest.parent / record['archive_directory']
    assert root.is_dir() and root.resolve().is_relative_to(manifest.parent)
    assert record['source_commit'].startswith('8afbe49')
    actual = {str(p.relative_to(root)) for p in root.rglob('*') if p.is_file()}
    assert actual == set(record['files']) and len(actual) == record['file_count']
    for name, digest in record['files'].items():
        path = root / name
        assert path.resolve().is_relative_to(root.resolve()) and not path.is_symlink()
        assert hashlib.sha256(path.read_bytes()).hexdigest() == digest, name
    sys.path.insert(0, str(root / 'review'))
    native = module('ecology_native_review', root / 'review_native.py')
    runtime = module('ecology_runtime_review', root / 'review/review_run.py')
    native_reports = {}
    for version in ['21', '25']:
        build = json.loads((root / ('java' + version) / 'build.json').read_text())
        totals = dict(tests=0, errors=0, failures=0, skipped=0)
        for path in (root / ('java' + version) / 'reports').rglob('TEST-*.xml'):
            suite = ET.parse(path).getroot()
            for key in totals:
                totals[key] += int(suite.attrib[key])
        assert totals == build['tests'] == dict(tests=982, errors=0, failures=0, skipped=0)
        assert build['plugin_sha256'] == record['plugins'][version]
        assert '[INFO] BUILD SUCCESS' in (root / ('verify-java' + version + '.log')).read_text()
        node = (root / ('node-java' + version + '.log')).read_text()
        for field, value in [('tests', 135), ('pass', 135), ('fail', 0)]:
            assert re.findall(r'^# ' + field + r' (\d+)$', node, re.M) == [str(value)]
        native_reports[version] = native.review(root / ('syscalls-java' + version), root / 'source/scripts')
        assert native_reports[version] == json.loads((root / ('native-java' + version + '-review.json')).read_text())
        assert json.loads((root / ('syscalls-java' + version) / 'result.json').read_text())['plugin_sha256'] == record['plugins'][version]
    assert re.search(r'Ran 32 tests in [\d.]+s\s+OK\s*$', (root / 'python.log').read_text())
    runtime_reports = {}
    for kind in ['paper', 'folia']:
        name = 'ecology-' + kind + '-01'
        worker = json.loads((root / (name + '-worker.json')).read_text())
        assert worker['exit_code'] == 0 and worker['finished_at']
        report = runtime.review(root / 'review' / name, 'ecology')
        raw = json.loads((root / 'review' / name / 'result.json').read_text())
        assert raw['plugin_sha256'] == record['plugins']['21']
        assert raw['script_sha256'] == hashlib.sha256((root / 'source/scripts/shared_ecology_recovery_smoke.mjs').read_bytes()).hexdigest()
        assert report == json.loads((root / (name + '-independent-review.json')).read_text())
        runtime_reports[kind] = report
    observed = json.loads((root / 'owned-processes.json').read_text())
    assert all(not p['present_at_observation'] for p in observed['processes'])
    return {'passed': True, 'files': len(actual), 'java_tests_each': 982, 'node_tests_each': 135,
            'python_tests': 32, 'native_cases': sum(v['cases'] for v in native_reports.values()),
            'native_decoded_records': sum(v['decoded_records'] for v in native_reports.values()),
            'restart_checks': sum(v['restarts'] for v in native_reports.values()),
            'runtime_checks': sum(v['checks'] for v in runtime_reports.values()),
            'runtime_snapshots': sum(v['decoded']['count'] for v in runtime_reports.values()),
            'observed_exited_pids': len(observed['processes'])}


if __name__ == '__main__':
    print(json.dumps(audit(sys.argv[1]), ensure_ascii=False))
