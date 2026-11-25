"""Portable checksum, room state and raw fault evidence review."""
from pathlib import Path
import hashlib
import importlib.util
import json
import sys
sys.dont_write_bytecode = True


def audit(summary_path):
    assert __debug__, 'Run without Python optimization'
    summary_path = Path(summary_path)
    root = summary_path.with_suffix('')
    summary = json.loads(summary_path.read_text())
    manifest = json.loads((root / 'manifest.json').read_text())
    assert manifest == summary['files']
    for name, value in manifest.items():
        path = root / name
        assert path.resolve().is_relative_to(root.resolve())
        assert hashlib.sha256(path.read_bytes()).hexdigest() == value, name
    assert {str(path.relative_to(root)) for path in root.rglob('*') if path.is_file()} == set(manifest) | {'manifest.json'}
    spec = importlib.util.spec_from_file_location('arena_storage_review', root / 'independent-review.py')
    reviewer = importlib.util.module_from_spec(spec); spec.loader.exec_module(reviewer)
    for jdk in ['21', '25']:
        build = summary['builds'][jdk]
        assert build['counts'] == dict(tests=637, failures=0, errors=0, skipped=0)
        assert build['changed_entries'] == ['dev/stargenesis/paper/ArenaRoomStore.class']
        assert build['signing_checks'] == 28 and build['signing_exit_code'] == 0
        text = (root / f'java{jdk}-signing.log').read_text()
        assert '# pass 28' in text and '# fail 0' in text
    text = (root / 'probe/node-tests.log').read_text()
    assert '# pass 49' in text and '# fail 0' in text
    assert 'Tests run: 29, Failures: 0, Errors: 0, Skipped: 0' in (root / 'probe/targeted-java21.log').read_text()
    before = (root / 'probe/before-probe.log').read_text()
    after = (root / 'probe/after-probe.log').read_text()
    assert 'directory_link_delete=DELETED_TARGET' in before
    assert 'directory_link_delete=REJECTED:IOException' in after
    assert 'fixture_restored=true' in before and 'fixture_restored=true' in after
    reuse = json.loads((root / 'node-reuse.json').read_text())
    assert reuse['log_sha256'] == manifest['probe/node-tests.log']
    for name, digest in reuse['files'].items(): assert manifest['source/' + name] == digest
    total_checks = total_snapshots = lifecycles = 0
    states = []
    assert len(summary['runtime']) == 2
    for run in summary['runtime']:
        kind = run['kind']
        raw = json.loads((root / kind / 'result.json').read_text())
        assert raw['lifecycle'] == 'completed' and raw['passed'] and not raw.get('error') and not raw.get('cleanup_error')
        assert all(raw['checks'].values()) and len(raw['checks']) == run['checks'] == 68
        assert raw['plugin_sha256'] == summary['builds']['21']['plugin_sha256']
        assert raw['script_sha256'] == manifest['source/scripts/arena_match_recovery_smoke.mjs']
        for name, digest in raw['admission_fixture']['sources'].items():
            assert digest == manifest['source/scripts/fixtures/arena-input/' + name]
        for filename, field in [('server.log', 'server_log_sha256'), ('commands.log', 'command_log_sha256')]:
            assert raw[field] == manifest[kind + '/' + filename]
        assert len(raw['lifecycles']) == 8 and len({p['pid'] for p in raw['lifecycles']}) == 8
        assert all(p['ready'] for p in raw['lifecycles'])
        assert [p['signal'] for p in raw['lifecycles']].count('SIGKILL') == 3
        assert sum(p['exit_code'] == 0 for p in raw['lifecycles']) == 5
        decoded = reviewer.review(root / kind, raw)
        assert decoded == run['independent_review'] == json.loads((root / kind / 'independent-review.json').read_text())
        commands = (root / kind / 'commands.log').read_text()
        server = (root / kind / 'server.log').read_text()
        assert server.count('Cannot restore arena rooms:') == 2
        assert commands.count('竞技房间未保存，旧状态仍有效：Arena match checkpoint path is not a directory') >= 4
        for name in ['readable-directory-link', 'dangling-directory-link']:
            assert raw['checks']['storage_' + name + '_stop_and_host_leave_rejected']
            assert raw['checks']['storage_' + name + '_preserves_exact_lobby']
        assert commands.count('竞技房间未能恢复：') >= 6
        assert raw['timeout_write_failures'] >= 3
        assert server.count('Arena turn timeout was not committed for') >= 3
        assert 'SGINPUT blocked-local-action | 竞技请求过于频繁或队列繁忙' in server
        assert 'SGINPUT blocked-peer-action | RETRY' in server
        normalized = {}
        for name, row in decoded['snapshots'].items():
            normalized[name] = {key: value for key, value in row.items() if key not in ['id', 'file_sha256']}
        states.append(normalized)
        total_checks += len(raw['checks']); total_snapshots += decoded['snapshot_count']; lifecycles += len(raw['lifecycles'])
    assert states[0] == states[1]
    return {'consistent': True, 'manifest_files': len(manifest), 'runtime_checks': total_checks,
            'decoded_checkpoints': total_snapshots, 'state_hashes_independently_recomputed': True,
            'paper_folia_states_equal_except_room_uuid': True, 'successful_runtime_lifecycles': lifecycles,
            'scope': 'Portable file hashes, independent ASCII room decoding, original lobbies, roster/actions/revisions '
                     'and arena/1 hash recomputation for the two-turn fixture, raw rejection logs and lifecycle records. '
                     'No cluster failover, human, machine power-loss or performance acceptance.'}


if __name__ == '__main__':
    print(json.dumps(audit(sys.argv[1]), indent=2))
