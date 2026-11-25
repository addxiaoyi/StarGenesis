"""Portable manifest, trust records, Ed25519 signatures and runtime evidence review."""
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
        assert build['counts'] == dict(tests=570, failures=0, errors=0, skipped=0)
        assert set(build['changed_entries']) == {
            'dev/stargenesis/paper/' + name + '.class' for name in [
                'DesignSigningTrustFileStore', 'DesignSigningTrustFileStore$TrustedKey',
                'ArenaReviewTrustFileStore', 'ArenaReviewTrustFileStore$TrustedReviewer', 'ArenaRulesetMenu']}
        assert build['signing_checks'] == 28 and build['signing_exit_code'] == 0
        signing = (root / f'java{jdk}-signing.log').read_text()
        assert '# pass 28' in signing and '# fail 0' in signing
        assert 'BUILD SUCCESS' in (root / f'java{jdk}-verify.log').read_text()
    assert '# pass 49' in (root / 'probe/node-tests.log').read_text()
    assert '# fail 0' in (root / 'probe/node-tests.log').read_text()
    assert 'Tests run: 46, Failures: 0, Errors: 0, Skipped: 0' in (root / 'probe/targeted-java21.log').read_text()
    before = (root / 'probe/before-probe.log').read_text()
    after = (root / 'probe/after-probe.log').read_text()
    for name in ['publisher', 'reviewer']:
        for operation, bad, good in [('list', 'FALSE_EMPTY', 'AccessDeniedException'),
                                      ('key', 'FALSE_ABSENT', 'IllegalStateException'),
                                      ('revoke', 'FALSE_ABSENT', 'AccessDeniedException')]:
            assert f'{name}_{operation}={bad}' in before
            assert f'{name}_{operation}=REJECTED:{good}' in after
        assert f'{name}_still_trusted_after_repair=true' in before
        assert f'{name}_still_trusted_after_repair=true' in after
    checks = snapshots = decisions = artifacts = lifecycles = 0
    assert {run['kind'] for run in summary['runtime']} == {'paper', 'folia'}
    for run in summary['runtime']:
        kind = run['kind']; directory = root / kind
        raw = json.loads((directory / 'result.json').read_text())
        assert raw['passed'] and raw['lifecycle'] == 'completed' and not raw.get('error') and not raw.get('cleanup_error')
        assert raw['trust_storage_access_checks'] and all(raw['checks'].values()) and len(raw['checks']) == 63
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
        checks += len(raw['checks']); snapshots += decoded['trust_snapshot_count']
        decisions += len(decoded['signed_decisions']); artifacts += len(decoded['signed_artifacts'])
        lifecycles += len(raw['restarts'])
    return {'consistent': True, 'manifest_files': len(manifest), 'runtime_checks': checks,
            'decoded_key_snapshots': snapshots, 'verified_review_signatures': decisions,
            'verified_design_signatures': artifacts, 'clean_jvm_lifecycles': lifecycles,
            'scope': 'Binary checksums, UUID/public-key bindings, independent Ed25519 signatures, failed '
                     'command replies, preserved records and normal restart recovery on a shared local host. '
                     'No human, physical power-loss, external exploit or performance acceptance.'}


if __name__ == '__main__':
    print(json.dumps(audit(sys.argv[1]), indent=2))
