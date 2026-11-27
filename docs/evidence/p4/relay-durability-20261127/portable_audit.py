"""Read-only audit of this candidate's build, native I/O faults and six proxy runs."""
import hashlib
import importlib.util
import json
from pathlib import Path
import re
import sys
import xml.etree.ElementTree as ET

sys.dont_write_bytecode = True


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def module(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    loaded = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(loaded)
    return loaded


def normalized(value):
    if isinstance(value, dict):
        return {key: False if key in ['hmac_verified_locally', 'hmac_verified_against_temporary_local_test_key']
                else normalized(item) for key, item in value.items()}
    if isinstance(value, list):
        return [normalized(item) for item in value]
    return value


def audit(manifest, root):
    root = root.resolve()
    names = set()
    for item in manifest['files']:
        path = (root / item['path']).resolve()
        assert root in path.parents and item['path'] not in names
        names.add(item['path'])
        assert path.stat().st_size == item['bytes'] and sha(path) == item['sha256'], item['path']
    assert names == {str(p.relative_to(root)) for p in root.rglob('*') if p.is_file() and '__pycache__' not in p.parts}
    source = json.loads((root / 'source-reference.json').read_text())
    assert source['commit'] == manifest['source_commit']
    for item in source['files']:
        path = root / 'source' / item['path']
        if path.exists():
            assert sha(path) == item['sha256'] and path.stat().st_size == item['bytes']
    files = json.loads((root / 'source-files.json').read_text())
    for name, digest in files.items():
        assert sha(root / 'source' / name) == digest
    builds = json.loads((root / 'builds.json').read_text())
    assert builds['passed'] and not builds.get('error') and builds['builds'] == manifest['builds']
    assert all(c['returncode'] == 0 for c in builds['commands'])
    assert manifest['maven_tests_per_jdk'] == 923 and manifest['node_tests_per_jdk'] == 135 and manifest['python_tests'] == 32
    assert 'Ran 32 tests' in (root / 'python.log').read_text() and '\nOK\n' in (root / 'python.log').read_text()
    assert 'PASS:' in (root / 'boundaries.log').read_text()
    native = module('review_syscalls', root / 'review_syscalls.py')
    natives = {}
    for version in ['21', '25']:
        raw = (root / f'verify-java{version}.log').read_text()
        totals = re.findall(r'^\[INFO\] Tests run: (\d+), Failures: (\d+), Errors: (\d+), Skipped: (\d+)\s*$', raw, re.M)
        assert len(totals) == 5 and sum(int(t[0]) for t in totals) == 923
        assert all(t[1:] == ('0', '0', '0') for t in totals) and 'BUILD SUCCESS' in raw
        assert builds['builds'][version]['tests'] == dict(tests=923, errors=0, failures=0, skipped=0)
        node = (root / f'node-java{version}.log').read_text()
        for text in ['# tests 135', '# pass 135', '# fail 0', '# cancelled 0', '# skipped 0']:
            assert re.search(r'^' + re.escape(text) + '$', node, re.M), text
        reports = list((root / f'java{version}/reports').glob('*.xml'))
        tests = [ET.parse(p).getroot().attrib for p in reports]
        assert len(tests) == 4 and sum(int(t['tests']) for t in tests) == 92
        assert all(all(int(t[k]) == 0 for k in ['failures', 'errors', 'skipped']) for t in tests)
        natives[version] = native.review(root / f'syscalls-java{version}', builds['builds'][version]['plugin_sha256'],
            sha(root / 'source/scripts/relay_outbox_durability_faults.py'),
            sha(root / 'source/scripts/fixtures/RelayOutboxDurabilityProbe.java'))
    assert manifest['syscall_cases_per_jdk'] == 30 and manifest['native_review'] == natives
    previous = json.loads((root / 'pre-correction/syscalls-java21-result.json').read_text())
    completed = json.loads((root / 'syscalls-java21/result.json').read_text())
    assert not previous['passed'] and len(previous['cases']) == 7 and previous['cases'] == completed['cases'][:7]
    assert previous['script_sha256'] == sha(root / 'pre-correction/relay_outbox_durability_faults.py')
    assert len(completed['resumes']) == 1 and completed['resumes'][0]['previous_script_sha256'] == previous['script_sha256']
    plan = json.loads((root / 'plan.json').read_text())
    assert plan['base_commit'] == manifest['source_parent'] and plan['plugin_sha256'] == builds['builds']['21']['plugin_sha256']
    for name, digest in plan['sources'].items():
        assert sha(root / 'source' / name) == digest
    initial = json.loads((root / 'plan-initial.json').read_text())
    assert initial['sources']['scripts/arena_cluster_runtime.mjs'] == sha(root / 'pre-correction/arena_cluster_runtime.mjs')
    for task in ['protocol-paper-01', 'protocol-folia-01', 'factory-paper-01', 'factory-folia-01']:
        assert initial['tasks'][task] == plan['tasks'][task]
    failed_folder = root / 'attempts/cluster-paper-01'
    failed = json.loads((failed_folder / 'result.json').read_text())
    failed_worker = json.loads((failed_folder / 'worker.json').read_text())
    assert not failed['passed'] and len(failed['checks']) == 13 and 'current.seen' in failed['error']
    assert failed_worker['exit_code'] == 1 and failed_worker['command'] == initial['tasks']['cluster-paper-01']
    for record in failed['servers'].values():
        assert sha(failed_folder / record['log_file']) == record['log_sha256'] and record['exit_code'] == 0
    for member in failed['cluster_cleanup']['closed']:
        assert sha(failed_folder / 'etcd' / Path(member['log']).name) == member['sha256']
    assert failed['cluster_cleanup']['process_exit_code'] == 0
    sys.path.insert(0, str(root / 'review'))
    review = module('review_run', root / 'review/review_run.py').review
    reports = {}
    checks = 0
    for task, command in plan['tasks'].items():
        folder = root / 'proxy' / task
        mode, kind, _ = task.split('-')
        for name, expected in plan['task_source_hashes'][task].items():
            path = root / 'pre-correction/arena_cluster_runtime.mjs' if mode != 'cluster' and name == 'scripts/arena_cluster_runtime.mjs' else root / 'source' / name
            assert sha(path) == expected
        raw = json.loads((folder / 'result.json').read_text())
        worker = json.loads((folder / 'worker.json').read_text())
        assert worker['exit_code'] == 0 and worker['command'] == command
        assert worker['script_sha256'] == raw['benchmark_script_sha256'] == plan['sources']['scripts/protocol_proxy_smoke.mjs']
        assert raw['plugin_jar_sha256'] == plan['plugin_sha256']
        assert len(raw['checks']) == (41 if mode == 'cluster' else 77) and all(raw['checks'].values())
        report = review(folder)
        local = json.loads((folder / 'independent-review-local.json').read_text())
        assert local['hmac_verified_locally'] and report == normalized(local)
        assert report['kind'] == kind and report['mode'] == mode
        checks += report['checks']
        reports[task] = report
        for server in ['hub_a', 'hub_b']:
            config = (folder / server / 'config-redacted.yml').read_text()
            assert 'allow-real-settlement: false' in config and 'EPHEMERAL_LOCAL_TEST_KEY_OMITTED' in config
    assert len(reports) == 6 and checks == manifest['proxy_checks'] == 390
    assert reports['factory-paper-01']['factory_paths']['final'] == reports['factory-folia-01']['factory_paths']['final']
    assert reports['cluster-paper-02']['cluster']['normalized_snapshots'] == reports['cluster-folia-01']['cluster']['normalized_snapshots']
    independent = {'snapshot_count': sum(r['snapshot_count'] for r in reports.values()),
                   'packet_count': sum(r['packet_count'] for r in reports.values()),
                   'all_original_packets_hmac_verified_locally': True,
                   'portable_rechecks_without_keys': True, 'matching_final_factory_state': True,
                   'matching_cluster_snapshot_semantics': True}
    assert independent == manifest['independent']
    assert manifest['cleanup']['all_recorded_pids_exited']
    return {'passed': True, 'files': len(names), 'maven_tests_per_jdk': 923, 'syscall_cases_per_jdk': 30,
            'native_records': sum(n['records'] for n in natives.values()), 'proxy_checks': checks,
            'independent': independent}


if __name__ == '__main__':
    path = Path(sys.argv[1]).resolve()
    print(json.dumps(audit(json.loads(path.read_text()), path.with_suffix('')), ensure_ascii=False))
