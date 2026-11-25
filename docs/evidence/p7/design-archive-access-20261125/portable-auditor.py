"""Portable archive manifest, canonical content, Ed25519 and runtime evidence review."""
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
    spec = importlib.util.spec_from_file_location('archive_review', root / 'independent-review.py')
    reviewer = importlib.util.module_from_spec(spec); spec.loader.exec_module(reviewer)
    for jdk in ['21', '25']:
        build = summary['builds'][jdk]
        assert build['counts'] == dict(tests=616, failures=0, errors=0, skipped=0)
        assert build['changed_entries'] and all(name == 'dev/stargenesis/paper/SignedDesignArchiveStore.class'
            or name.startswith('dev/stargenesis/paper/SignedDesignArchiveStore$') for name in build['changed_entries'])
        assert build['signing_checks'] == 28 and build['signing_exit_code'] == 0
        signing = (root / f'java{jdk}-signing.log').read_text()
        assert '# pass 28' in signing and '# fail 0' in signing
        assert 'BUILD SUCCESS' in (root / f'java{jdk}-verify.log').read_text()
    node = (root / 'probe/node-tests.log').read_text()
    assert '# pass 49' in node and '# fail 0' in node
    reuse = json.loads((root / 'node-reuse.json').read_text())
    assert reuse['log_sha256'] == manifest['probe/node-tests.log']
    for name, digest in reuse['files'].items(): assert manifest['source/' + name] == digest
    assert 'Tests run: 37, Failures: 0, Errors: 0, Skipped: 0' in (root / 'probe/targeted-java21.log').read_text()
    before = (root / 'probe/before-probe.log').read_text()
    after = (root / 'probe/after-probe.log').read_text()
    for operation, bad in [('archive_list', 'FALSE_EMPTY'), ('archive_lookup', 'FALSE_ABSENT'),
                            ('archive_search_lookup', 'FALSE_ABSENT')]:
        assert f'{operation}={bad}' in before
        assert f'{operation}=REJECTED:AccessDeniedException' in after
    assert 'archive_directory_link_lookup=FOLLOWED_LINK' in before
    assert 'archive_directory_link_lookup=REJECTED:IOException' in after
    for field in ['parent_fault_effective', 'archive_preserved', 'archive_restored']:
        assert f'{field}=true' in before and f'{field}=true' in after
    checks = artifacts = lifecycles = 0
    assert {run['kind'] for run in summary['runtime']} == {'paper', 'folia'}
    for run in summary['runtime']:
        kind = run['kind']; directory = root / kind
        raw = json.loads((directory / 'result.json').read_text())
        assert raw['passed'] and raw['lifecycle'] == 'completed' and not raw.get('error') and not raw.get('cleanup_error')
        assert all(raw['checks'].values()) and len(raw['checks']) == run['checks'] == 36
        assert raw['plugin_sha256'] == summary['builds']['21']['plugin_sha256']
        assert raw['script_sha256'] == manifest['source/scripts/design_archive_smoke.mjs']
        assert raw['artifact']['example_sha256'] == manifest['source/stargenesis-design/src/main/resources/examples/blueprint.json']
        for name, field in [('server.log', 'server_log_sha256'), ('commands.log', 'command_log_sha256')]:
            assert raw[field] == manifest[kind + '/' + name]
        assert len(raw['lifecycles']) == len({r['pid'] for r in raw['lifecycles']}) == 2
        assert all(r['ready'] and r['exit_code'] == 0 and not r.get('signal') for r in raw['lifecycles'])
        decoded = reviewer.review(directory, raw)
        assert decoded == run['independent_review'] == json.loads((directory / 'independent-review.json').read_text())
        server = (directory / 'server.log').read_text(); commands = (directory / 'commands.log').read_text()
        assert server.count('Design signing operation failed:') >= 28
        assert server.count('Design signing key is not trusted for this author') == 2
        assert 'Signed design archive hash does not match its filename' in server
        assert sum('StarGenesis ready |' in line and 'real-settlement=disabled' in line
                   for line in server.splitlines()) == 2
        assert server.count('Signed design archive | records=0') == 1
        assert server.count('No signed design matches that artifact hash.') == 1
        assert server.count('Trusted design publishers | count=0') == 1
        assert commands.count('CONSOLE > genesis design import blueprint') >= 10
        assert 'Could not pass event' not in server and 'Unhandled exception executing command' not in server
        assert 'allow-real-settlement: false' in (directory / 'plugins/StarGenesis/config.yml').read_text()
        checks += len(raw['checks']); artifacts += decoded['package_copy_count']; lifecycles += len(raw['lifecycles'])
    return {'consistent': True, 'manifest_files': len(manifest), 'runtime_checks': checks,
            'verified_package_copies': artifacts, 'clean_jvm_lifecycles': lifecycles,
            'scope': 'Independent canonical content/hash and Ed25519 review, explicit command errors, '
                     'preserved archive bytes and trust revocation across normal restarts on a shared host. '
                     'No human, physical power-loss, external exploit or performance acceptance.'}


if __name__ == '__main__':
    print(json.dumps(audit(sys.argv[1]), indent=2))
