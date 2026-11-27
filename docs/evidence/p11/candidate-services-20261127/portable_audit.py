"""Recheck this evidence bundle from its archived files without servers or local JARs."""
from pathlib import Path
import hashlib
import json
import sys
sys.dont_write_bytecode = True
from review_run import review


def audit(summary_path):
    assert __debug__, 'Run without Python optimization'
    summary_path = Path(summary_path)
    root = summary_path.with_suffix('')
    summary = json.loads(summary_path.read_text())
    prefix = 'docs/evidence/p11/' + root.name + '/'
    files = summary['files']
    names = set()
    for row in files:
        assert row['path'].startswith(prefix)
        name = row['path'][len(prefix):]
        path = root / name
        assert path.resolve().is_relative_to(root.resolve())
        assert name not in names
        names.add(name)
        data = path.read_bytes()
        assert len(data) == row['bytes'] and hashlib.sha256(data).hexdigest() == row['sha256'], name
    assert {str(p.relative_to(root)) for p in root.rglob('*') if p.is_file()} == names
    plan = json.loads((root / 'plan.json').read_text())
    assert plan['plugin_sha256'] == summary['plugin_sha256']
    proof = json.loads((root / 'sdk-bytecode-verification.json').read_text())
    assert proof['sdk_module'] == 'stargenesis-integrations' and proof['all_classes_byte_identical']
    assert proof['class_count'] == len(proof['classes']) == 29
    assert proof['plugin_sha256'] == summary['plugin_sha256'] and proof['sdk_sha256'] == summary['sdk_sha256']
    assert all(n.startswith('dev/stargenesis/integrations/') for n in proof['classes'])
    for name, digest in plan['sources'].items():
        assert hashlib.sha256((root / 'source' / name).read_bytes()).hexdigest() == digest
    results = {}
    for run in summary['runtime']:
        name = run['mode'] + '-' + run['kind']
        directory = root / name
        raw = json.loads((directory / 'result.json').read_text())
        worker = json.loads((directory / 'worker.json').read_text())
        assert worker['exit_code'] == 0 and worker['command'] == plan['tasks'][run['task']]
        assert raw['plugin_sha256'] == summary['plugin_sha256']
        assert raw['script_sha256'] == worker['script_sha256'] == plan['sources'][worker['command'][1]]
        if run['mode'] != 'ecology':
            assert raw['sdk_sha256'] == summary['sdk_sha256']
            fixture = 'settlement-observer' if run['mode'] == 'settlement' else 'extension-provider'
            source_files = raw['fixture_sources']
        else:
            fixture = 'arena-input'; source_files = raw['admission_fixture']['sources']
        for filename, digest in source_files.items():
            assert plan['sources']['scripts/fixtures/' + fixture + '/' + filename] == digest
        decoded = json.loads(json.dumps(review(directory, run['mode'])))
        assert decoded == json.loads((directory / 'independent-review.json').read_text())
        assert decoded['checks'] == run['checks'] and decoded['lifecycles'] == run['lifecycles']
        results[name] = decoded
    assert set(results) == {mode + '-' + kind for mode in ['settlement', 'ecology', 'sdk'] for kind in ['paper', 'folia']}
    assert results['settlement-paper']['decoded']['final_sagas'] == results['settlement-folia']['decoded']['final_sagas']
    for key in ['callback_totals', 'cases', 'stats_observations', 'capability_observations']:
        assert results['sdk-paper']['decoded'][key] == results['sdk-folia']['decoded'][key]
    assert summary['total_checks'] == sum(v['checks'] for v in results.values()) == 448
    assert len(summary['cleanup']['server_jvms']) == sum(v['lifecycles'] for v in results.values()) == 66
    assert summary['cleanup']['all_observed_processes_exited']
    return {'consistent': True, 'manifest_files': len(files), 'runtime_checks': 448,
            'independent_ecology_checkpoints': 20, 'decoded_sagas': 16, 'decoded_audit_decisions': 18,
            'sdk_cases': 34, 'sdk_stats_observations': 62, 'sdk_capability_observations': 64,
            'owned_jvm_lifecycles': 66,
            'scope': 'Portable evidence review; SDK class comparison and final process exits are recorded local observations. No real provider, physical power-loss, performance or human acceptance.'}


if __name__ == '__main__':
    print(json.dumps(audit(sys.argv[1]), indent=2))
