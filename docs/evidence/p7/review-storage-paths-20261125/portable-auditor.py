"""Portable manifest, directory/cleanup faults, review records, published content and Ed25519 verification."""
from pathlib import Path
import hashlib
import importlib.util
import json
import sys
sys.dont_write_bytecode = True


def audit(path):
    assert __debug__, 'Run without Python optimization'
    path = Path(path); root = path.with_suffix(''); summary = json.loads(path.read_text())
    manifest = json.loads((root / 'manifest.json').read_text())
    assert manifest == summary['files']
    for name, value in manifest.items():
        target = root / name; assert target.resolve().is_relative_to(root.resolve())
        assert hashlib.sha256(target.read_bytes()).hexdigest() == value, name
    assert {str(p.relative_to(root)) for p in root.rglob('*') if p.is_file()} == set(manifest) | {'manifest.json'}
    spec = importlib.util.spec_from_file_location('trust_review', root / 'independent-review.py')
    reviewer = importlib.util.module_from_spec(spec); spec.loader.exec_module(reviewer)
    for jdk in ['21', '25']:
        build = summary['builds'][jdk]
        assert build['counts'] == dict(tests=740, failures=0, errors=0, skipped=0)
        assert build['changed_entries'] and all(name == 'dev/stargenesis/paper/ArenaReviewQueue.class'
            or name.startswith('dev/stargenesis/paper/ArenaReviewQueue$') for name in build['changed_entries'])
        assert build['signing_checks'] == 28 and build['signing_exit_code'] == 0
        signing = (root / f'java{jdk}-signing.log').read_text()
        assert '# pass 28' in signing and '# fail 0' in signing
        assert 'BUILD SUCCESS' in (root / f'java{jdk}-verify.log').read_text()
    assert '# pass 49' in (root / 'probe/node-tests.log').read_text()
    assert '# fail 0' in (root / 'probe/node-tests.log').read_text()
    assert 'Tests run: 90, Failures: 0, Errors: 0, Skipped: 0' in (root / 'probe/targeted-java21.log').read_text()
    before = (root / 'probe/before-probe.log').read_text()
    after = (root / 'probe/after-probe.log').read_text()
    for operation in ['data-list', 'reviews-list', 'pending-resubmit', 'decisions-inspect',
                      'pending-cleanup', 'record-link-cleanup', 'record-directory-cleanup']:
        assert operation + ' rejected=false' in before
        assert operation + ' rejected=true pathPreserved=true targetPreserved=true' in after
    assert 'pending-cleanup rejected=false pathPreserved=true targetPreserved=false' in before
    for operation in ['record-link-cleanup', 'record-directory-cleanup']:
        assert operation + ' rejected=false pathPreserved=false targetPreserved=true' in before
    assert 'temporaryFixturesRemoved=true' in before and 'temporaryFixturesRemoved=true' in after
    path_snapshots = path_faults = 0
    checks = snapshots = decisions = artifacts = lifecycles = review_snapshots = published_snapshots = release_paths = 0
    assert {run['kind'] for run in summary['runtime']} == {'paper', 'folia'}
    for run in summary['runtime']:
        kind = run['kind']; directory = root / kind
        raw = json.loads((directory / 'result.json').read_text())
        assert raw['passed'] and raw['lifecycle'] == 'completed' and not raw.get('error') and not raw.get('cleanup_error')
        assert raw['trust_storage_access_checks'] and raw['review_storage_access_checks'] and raw['published_storage_access_checks'] and all(raw['checks'].values()) and raw['review_path_checks'] and len(raw['checks']) == 208
        assert raw['plugin_sha256'] == summary['builds']['21']['plugin_sha256']
        assert raw['script_sha256'] == manifest['source/scripts/arena_recovery_smoke.mjs']
        assert raw['fixture_source_sha256'] == manifest['source/scripts/fixtures/ArenaRecoveryFixtures.java']
        for name, field in [('server.log', 'server_log_sha256'), ('commands.log', 'command_log_sha256')]:
            assert raw[field] == manifest[kind + '/' + name]
        assert len(raw['restarts']) == 3 and len({r['pid'] for r in raw['restarts']}) == 3
        assert all(r['ready'] and r['exit_code'] == 0 and not r.get('signal') for r in raw['restarts'])
        decoded = reviewer.review(directory, raw)
        assert decoded == run['independent_review'] == json.loads((directory / 'independent-review.json').read_text())
        server = (directory / 'server.log').read_text(); commands = (directory / 'commands.log').read_text()
        assert server.count('Design signing operation failed:') >= 35
        assert 'Design signing operation failed: Cannot read trusted publisher key' in server
        assert '竞技规则集审核未通过：Cannot read trusted arena reviewer key' in commands
        assert '竞技规则集审核未完成：Cannot read trusted arena reviewer key' in commands
        assert '竞技规则集审核未通过：No trusted Ed25519 key is pinned for this reviewer' in commands
        assert '竞技规则集审核未完成：No trusted Ed25519 key is pinned for this reviewer' in commands
        assert sum('StarGenesis ready |' in line and 'real-settlement=disabled' in line
                   for line in server.splitlines()) == 3
        assert server.count('Arena review archive could not be read; no decision state is available.') >= 10
        assert 'Unknown arena review decision.' not in server
        assert 'No persisted arena approval exists for this candidate' not in server
        assert commands.count('无法读取竞技审核队列：') >= 5
        assert commands.count('无法读取竞技规则集发布目录：') == 10
        assert 'Published release identity does not match its path' in server
        assert 'Could not pass event' not in server and 'Unhandled exception executing command' not in server
        path_snapshots += decoded['path_snapshot_count']
        path_faults += decoded['path_fault_count']
        assert decoded['path_snapshot_count'] == 152 and decoded['path_fault_count'] == 18
        published_snapshots += decoded['published_snapshot_count']
        release_paths += len(decoded['validated_release_paths'])
        review_snapshots += decoded['review_snapshot_count']
        checks += len(raw['checks']); snapshots += decoded['trust_snapshot_count']
        decisions += len(decoded['signed_decisions']); artifacts += len(decoded['signed_artifacts'])
        lifecycles += len(raw['restarts'])
    return {'consistent': True, 'manifest_files': len(manifest), 'runtime_checks': checks,
            'decoded_path_snapshots': path_snapshots, 'path_faults': path_faults,
            'decoded_published_snapshots': published_snapshots, 'validated_release_paths': release_paths,
            'decoded_review_snapshots': review_snapshots, 'decoded_key_snapshots': snapshots, 'verified_review_signatures': decisions,
            'verified_design_signatures': artifacts, 'clean_jvm_lifecycles': lifecycles,
            'scope': 'Binary checksums, UUID/public-key bindings, independent Ed25519 signatures, failed '
                     'command replies, directory/record preservation, immutable decisions, published content hashes and restart recovery on a shared host. '
                     'No human, physical power-loss, external exploit or performance acceptance.'}


if __name__ == '__main__':
    print(json.dumps(audit(sys.argv[1]), indent=2))
