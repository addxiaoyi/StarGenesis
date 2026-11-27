"""Review archived builds, native commit traces, public pins, signatures and runtime logs without servers."""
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
    loaded = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(loaded)
    return loaded


def audit(manifest):
    assert __debug__, 'Run without Python optimization'
    manifest = Path(manifest).resolve()
    record = json.loads(manifest.read_text())
    root = manifest.parent / record['archive_directory']
    assert root.is_dir() and root.resolve().is_relative_to(manifest.parent)
    assert record['source_commit'].startswith('e3d64b1')
    actual = {str(p.relative_to(root)) for p in root.rglob('*') if p.is_file()}
    assert actual == set(record['files']) and len(actual) == record['file_count']
    for name, digest in record['files'].items():
        path = root / name
        assert path.resolve().is_relative_to(root.resolve()) and not path.is_symlink()
        assert hashlib.sha256(path.read_bytes()).hexdigest() == digest, name
    native = module('trust_native_audit', root / 'review_native.py')
    crypto = module('trust_crypto_audit', root / 'review_crypto.py')
    native_reports = []
    for version in ['21', '25']:
        build = json.loads((root / ('java' + version) / 'build.json').read_text())
        totals = dict(tests=0, errors=0, failures=0, skipped=0)
        for path in (root / ('java' + version) / 'reports').rglob('TEST-*.xml'):
            suite = ET.parse(path).getroot()
            for key in totals: totals[key] += int(suite.attrib[key])
        assert totals == build['tests'] == dict(tests=1068, errors=0, failures=0, skipped=0)
        assert build['plugin_sha256'] == record['plugins'][version]
        assert '[INFO] BUILD SUCCESS' in (root / ('verify-java' + version + '.log')).read_text()
        node = (root / ('node-java' + version + '.log')).read_text()
        for field, value in [('tests', 135), ('pass', 135), ('fail', 0)]:
            assert re.findall(r'^# ' + field + r' (\d+)$', node, re.M) == [str(value)]
        for kind in ['publisher', 'reviewer']:
            name = 'syscalls-java' + version + '-' + kind
            decoded = native.review(root / name, root / 'source/scripts')
            assert decoded == json.loads((root / (name + '-independent-review.json')).read_text())
            assert json.loads((root / name / 'result.json').read_text())['plugin_sha256'] == record['plugins'][version]
            native_reports.append(decoded)
    assert re.search(r'Ran 32 tests in [\d.]+s\s+OK\s*$', (root / 'python.log').read_text())
    assert 'PASS:' in (root / 'boundaries.log').read_text()
    assert 'Tests run: 110, Failures: 0, Errors: 0, Skipped: 0' in (root / 'targeted-java21-02.log').read_text()
    checks = snapshots = decisions = artifacts = lifecycles = 0
    for kind in ['paper', 'folia']:
        name = 'trust-' + kind + '-01'
        worker = json.loads((root / (name + '-worker.json')).read_text())
        assert worker['exit_code'] == 0 and worker['finished_at']
        directory = root / 'review' / name
        raw = json.loads((directory / 'result.json').read_text())
        assert raw['passed'] and raw['lifecycle'] == 'completed' and not raw.get('error') and not raw.get('cleanup_error')
        assert raw['trust_storage_access_checks'] and all(raw['checks'].values()) and len(raw['checks']) == 63
        assert raw['plugin_sha256'] == record['plugins']['21']
        assert raw['script_sha256'] == record['files']['source/scripts/arena_recovery_smoke.mjs']
        assert raw['fixture_source_sha256'] == record['files']['source/scripts/fixtures/ArenaRecoveryFixtures.java']
        for file, field in [('server.log', 'server_log_sha256'), ('commands.log', 'command_log_sha256')]:
            assert raw[field] == record['files']['review/' + name + '/' + file]
        assert len(raw['restarts']) == 3 and len({r['pid'] for r in raw['restarts']}) == 3
        assert all(r['ready'] and r['exit_code'] == 0 and not r.get('signal') for r in raw['restarts'])
        decoded = crypto.review(directory, raw)
        assert decoded == json.loads((directory / 'independent-review.json').read_text())
        server = (directory / 'server.log').read_text()
        commands = (directory / 'commands.log').read_text()
        assert server.count('Design signing operation failed:') >= 35
        assert 'Design signing operation failed: Cannot read trusted publisher key' in server
        for prefix in ['竞技规则集审核未通过：', '竞技规则集审核未完成：']:
            assert prefix + 'Cannot read trusted arena reviewer key' in commands
            assert prefix + 'No trusted Ed25519 key is pinned for this reviewer' in commands
        assert sum('StarGenesis ready |' in line and 'real-settlement=disabled' in line for line in server.splitlines()) == 3
        assert 'allow-real-settlement: false' in (directory / 'config.yml').read_text()
        checks += len(raw['checks']); snapshots += decoded['trust_snapshot_count']
        decisions += len(decoded['signed_decisions']); artifacts += len(decoded['signed_artifacts'])
        lifecycles += len(raw['restarts'])
    observed = json.loads((root / 'owned-processes.json').read_text())
    assert all(not p['present_at_observation'] for p in observed['processes'])
    return {'passed': True, 'files': len(actual), 'java_tests_each': 1068, 'node_tests_each': 135,
            'python_tests': 32, 'native_cases': sum(v['cases'] for v in native_reports),
            'native_public_pins': sum(v['decoded_public_pins'] for v in native_reports),
            'native_restart_checks': sum(v['restart_checks'] for v in native_reports),
            'runtime_checks': checks, 'runtime_public_pin_snapshots': snapshots,
            'verified_review_signatures': decisions, 'verified_design_signatures': artifacts,
            'clean_runtime_lifecycles': lifecycles, 'observed_exited_pids': len(observed['processes'])}


if __name__ == '__main__':
    print(json.dumps(audit(sys.argv[1]), ensure_ascii=False))
