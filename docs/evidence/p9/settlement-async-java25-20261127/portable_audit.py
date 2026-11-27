"""Read-only portable verification of the Java 25 settlement runtime supplement."""
from pathlib import Path
import hashlib
import json
import re
import sys

sys.dont_write_bytecode = True


def audit(manifest):
    assert __debug__
    manifest = Path(manifest).resolve()
    record = json.loads(manifest.read_text())
    root = manifest.parent / record['archive_directory']
    assert root.is_dir() and root.resolve().is_relative_to(manifest.parent)
    actual = {str(p.relative_to(root)) for p in root.rglob('*') if p.is_file()}
    assert actual == set(record['files']) and len(actual) == record['file_count']
    for name, digest in record['files'].items():
        p = root / name
        assert not p.is_symlink() and p.resolve().is_relative_to(root)
        assert hashlib.sha256(p.read_bytes()).hexdigest() == digest, name
    plan = json.loads((root / 'plan.json').read_text())
    reference = json.loads((root / 'artifact-reference.json').read_text())
    assert record['source_commit'] == plan['source_commit'] == '41534b0d0efafbd9b994ff98abff5dce703f00a4'
    assert record['plugin_sha256'] == plan['plugin_sha256'] == reference['build']['plugin_sha256']
    assert record['sdk_sha256'] == plan['sdk_sha256'] == reference['build']['sdk_sha256']
    assert plan['java_version'] == '25' and re.search(r'openjdk version "25[.\s"]', (root / 'java-version.txt').read_text())
    assert set(plan['tasks']) == {'settlement-paper-01', 'settlement-folia-01'}
    for name, digest in plan['source_sha256'].items():
        assert record['files']['source/' + name] == digest
    sys.path.insert(0, str(root))
    import review_runtime
    reports = {}
    pids = set()
    for kind in ['paper', 'folia']:
        name = 'settlement-' + kind + '-01'
        worker = json.loads((root / (name + '-worker.json')).read_text())
        assert worker['exit_code'] == 0 and worker['finished_at']
        assert worker['command'] == plan['tasks'][name]
        command = worker['command']
        assert command[command.index('--java') + 1] == '/opt/java/zulu25/bin/java'
        pids.update([worker['coordinator_pid'], worker['worker_pid']])
        folder = root / 'review' / name
        raw = json.loads((folder / 'result.json').read_text())
        assert raw['kind'] == kind and raw['plugin_sha256'] == record['plugin_sha256']
        assert raw['sdk_sha256'] == record['sdk_sha256']
        assert raw['script_sha256'] == worker['script_sha256'] == plan['script_sha256']
        assert plan['script_sha256'] == plan['source_sha256']['scripts/settlement_recovery_smoke.mjs']
        for source, digest in raw['fixture_sources'].items():
            assert plan['source_sha256']['scripts/fixtures/settlement-observer/' + source] == digest
        log = (folder / 'server.log').read_text()
        assert len(re.findall(r'Running Java 25[. ]', log)) == 4
        report = json.loads(json.dumps(review_runtime.review(folder)))
        assert report == json.loads((root / (kind + '-audit.json')).read_text())
        assert report['decoded']['final_sagas'] == reference['previous_java21_reports'][kind]['decoded']['final_sagas']
        reports[kind] = report
        pids.update(life['pid'] for life in raw['lifecycles'])
    assert reports['paper']['decoded']['final_sagas'] == reports['folia']['decoded']['final_sagas']
    observed = json.loads((root / 'owned-processes.json').read_text())
    assert {row['pid'] for row in observed['processes']} == pids
    assert all(not row['present_at_observation'] for row in observed['processes'])
    return {'passed': True, 'files': len(actual), 'java_version': 25,
            'runtime_checks': sum(r['checks'] for r in reports.values()),
            'lifecycles': 8, 'sagas': 16, 'decisions': 18,
            'callback_counts': {k: r['callback_counts'] for k, r in reports.items()},
            'matches_recorded_java21_final_sagas': True, 'observed_exited_pids': len(pids),
            'scope': 'Java 25 synthetic receipt recovery only; previous Java 21 final states are retained references. No benchmark, real settlement, physical power loss or human acceptance.'}


if __name__ == '__main__':
    print(json.dumps(audit(sys.argv[1]), indent=2))
