"""Portable ecology storage evidence audit, including independent ecology/4 state hashes."""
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
    spec = importlib.util.spec_from_file_location('ecology_review', root / 'independent-review.py')
    reviewer = importlib.util.module_from_spec(spec); spec.loader.exec_module(reviewer)
    validation = json.loads((root / 'auditor-validation.json').read_text())
    assert validation['reviewer_sha256'] == manifest['independent-review.py']
    assert len(validation['validated_historical_snapshots']) == 16
    assert validation['tick_tamper_without_hash_change_rejected']
    for jdk in ['21', '25']:
        build = summary['builds'][jdk]
        assert build['counts'] == dict(tests=634, failures=0, errors=0, skipped=0)
        assert build['changed_entries'] == ['dev/stargenesis/paper/EcologyGroupStore.class']
        assert build['signing_checks'] == 28 and build['signing_exit_code'] == 0
        signing = (root / f'java{jdk}-signing.log').read_text()
        assert '# pass 28' in signing and '# fail 0' in signing
        assert 'BUILD SUCCESS' in (root / f'java{jdk}-verify.log').read_text()
    node = (root / 'probe/node-tests.log').read_text()
    assert '# pass 49' in node and '# fail 0' in node
    reuse = json.loads((root / 'node-reuse.json').read_text())
    assert reuse['log_sha256'] == manifest['probe/node-tests.log']
    for name, digest in reuse['files'].items(): assert manifest['source/' + name] == digest
    assert 'Tests run: 43, Failures: 0, Errors: 0, Skipped: 0' in (root / 'probe/targeted-java21.log').read_text()
    before = (root / 'probe/before-probe.log').read_text(); after = (root / 'probe/after-probe.log').read_text()
    for name, bad in [('record_link_save', 'REPLACED_LINK'), ('directory_link_load', 'FOLLOWED_LINK'),
                       ('directory_link_delete', 'DELETED_TARGET')]:
        assert f'{name}={bad}' in before and f'{name}=REJECTED:IOException' in after
    for name in ['linked_record_bytes_preserved', 'fixture_restored']:
        assert f'{name}=true' in before and f'{name}=true' in after
    checks = snapshots = crashes = clean_exits = startup_rejections = 0
    assert {run['kind'] for run in summary['runtime']} == {'paper', 'folia'}
    for run in summary['runtime']:
        kind = run['kind']; directory = root / kind
        raw = json.loads((directory / 'result.json').read_text())
        assert raw['passed'] and raw['lifecycle'] == 'completed' and not raw.get('error') and not raw.get('cleanup_error')
        assert raw['storage_access_checks'] and all(raw['checks'].values()) and len(raw['checks']) == run['checks'] == 76
        assert raw['plugin_sha256'] == summary['builds']['21']['plugin_sha256']
        assert raw['script_sha256'] == manifest['source/scripts/shared_ecology_recovery_smoke.mjs']
        for name, digest in raw['admission_fixture']['sources'].items():
            assert digest == manifest['source/scripts/fixtures/arena-input/' + name]
        for name, field in [('server.log', 'server_log_sha256'), ('commands.log', 'command_log_sha256')]:
            assert raw[field] == manifest[kind + '/' + name]
        assert len(raw['lifecycles']) == len({r['pid'] for r in raw['lifecycles']}) == 12
        ready = [r for r in raw['lifecycles'] if r['ready']]
        rejected = [r for r in raw['lifecycles'] if r.get('plugin_rejected')]
        assert len(ready) == len(rejected) == 6
        assert all(r['exit_code'] == 0 and not r.get('signal') for r in rejected)
        assert all(r['signal'] == 'SIGKILL' for r in ready[-5:-1])
        assert ready[0]['exit_code'] == ready[-1]['exit_code'] == 0
        assert raw['requested_fault_seconds'] == 180
        fault = raw['sustained_fault']
        assert fault['attempts'] >= 20 and fault['failed_commits_logged'] >= fault['attempts']
        assert 179 <= fault['elapsed_seconds'] <= 195
        admission = raw['input_admission']
        for key, value in {'attempts': 2000, 'first_actor_pending': 4, 'total_pending_with_other_actor': 5,
                           'rejected': 1996, 'completed_after_drain': 5, 'rejected_clicks': 2}.items():
            assert admission[key] == value
        assert admission['actor_id'] == raw['players'][0] and admission['other_actor_id'] == raw['players'][1]
        assert admission['checkpoint_before'] == admission['checkpoint_after_rejections'] == raw['checkpoints']['initial']['file_sha256']
        decoded = reviewer.review(directory, raw)
        assert decoded == run['independent_review'] == json.loads((directory / 'independent-review.json').read_text())
        server = (directory / 'server.log').read_text(); commands = (directory / 'commands.log').read_text()
        assert server.count('StarGenesis startup rejected: Cannot restore shared ecology checkpoints') == 6
        assert sum('StarGenesis ready |' in line and 'real-settlement=disabled' in line
                   for line in server.splitlines()) == 6
        assert server.count('Shared ecology state was not committed:') >= fault['attempts'] + 20
        assert commands.count('共享生态未保存，旧状态仍有效') >= fault['attempts'] + 20
        assert 'Could not pass event' not in server and 'Unhandled exception executing command' not in server
        assert 'allow-real-settlement: false' in (directory / 'plugins/StarGenesis/config.yml').read_text()
        checks += len(raw['checks']); snapshots += decoded['count']; crashes += 4; clean_exits += 8; startup_rejections += 6
    return {'consistent': True, 'manifest_files': len(manifest), 'runtime_checks': checks,
            'independently_verified_checkpoints_and_state_hashes': snapshots, 'owned_jvm_crashes': crashes,
            'clean_jvm_exits': clean_exits, 'intentional_plugin_startup_rejections': startup_rejections,
            'scope': 'Binary checksums, group/owner identity, exact checkpoint preservation, independently '
                     'recomputed ecology/4 state hashes and conservation totals; three offline clients on '
                     'a shared host. No human, physical power-loss or performance acceptance.'}


if __name__ == '__main__':
    print(json.dumps(audit(sys.argv[1]), indent=2))
