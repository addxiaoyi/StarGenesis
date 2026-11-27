"""Read-only integrity, binary-state and command-trace review of this archive."""
from pathlib import Path
import hashlib
import json
import sys
sys.dont_write_bytecode = True


def review_archive(path):
    assert __debug__, 'Run without Python optimization'
    path = Path(path).resolve()
    root = path.with_suffix('')
    summary = json.loads(path.read_text())
    prefix = 'docs/evidence/p8/' + root.name + '/'
    names = set()
    for row in summary['files']:
        assert row['path'].startswith(prefix)
        name = row['path'][len(prefix):]
        file = root / name
        assert file.resolve().is_relative_to(root) and name not in names
        names.add(name)
        data = file.read_bytes()
        assert hashlib.sha256(data).hexdigest() == row['sha256'] and len(data) == row['bytes'], name
    assert {str(p.relative_to(root)) for p in root.rglob('*') if p.is_file()} == names
    sys.path.insert(0, str(root / 'source/scripts'))
    sys.path.insert(0, str(root))
    from audit_arena_endurance import audit
    from review_endurance import review
    result = json.loads((root / 'result.json').read_text())
    decoded = audit(result, summary['plugin_sha256'], 120)
    saved = json.loads((root / 'portable-audit.json').read_text())
    assert decoded == {k: v for k, v in saved.items() if k != 'result_sha256'}
    assert saved['result_sha256'] == hashlib.sha256((root / 'result.json').read_bytes()).hexdigest()
    independent = review(root)
    assert independent == summary['independent_review'] == json.loads((root / 'independent-review.json').read_text())
    assert saved == summary['portable_audit'] and summary['passed'] is True
    plan = json.loads((root / 'plan.json').read_text())
    worker = json.loads((root / 'worker.json').read_text())
    assert worker['exit_code'] == 0 and worker['command'] == plan['command']
    assert plan['plugin_sha256'] == summary['plugin_sha256']
    for name, digest in plan['sources'].items():
        assert hashlib.sha256((root / 'source' / name).read_bytes()).hexdigest() == digest, name
    assert summary['cleanup'] == json.loads((root / 'cleanup.json').read_text())
    assert summary['cleanup']['all_observed_processes_exited'] is True
    return {'consistent': True, 'manifest_files': len(names), 'rounds': 120,
            'state_hashes_recomputed': independent['simulation_state_hashes_recomputed'],
            'probe_transcript_snapshots': independent['transcript_snapshots'],
            'scope': 'Portable file, state and trace review. Live cleanup was observed on the original host.'}


if __name__ == '__main__':
    print(json.dumps(review_archive(sys.argv[1]), indent=2))
