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
        assert build['counts'] == dict(tests=550, failures=0, errors=0, skipped=0)
        assert build['changed_entries'] == ['dev/stargenesis/paper/ArenaRoomStore.class']
        assert build['signing_checks'] == 28 and build['signing_exit_code'] == 0
        text = (root / f'java{jdk}-signing.log').read_text()
        assert '# pass 28' in text and '# fail 0' in text
    text = (root / 'probe/node-tests.log').read_text()
    assert '# pass 49' in text and '# fail 0' in text
    assert 'Tests run: 51, Failures: 0, Errors: 0, Skipped: 0' in (root / 'probe/targeted-java21.log').read_text()
    before = (root / 'probe/before-probe.log').read_text()
    after = (root / 'probe/after-probe.log').read_text()
    assert 'load_under_parent_fault=FALSE_EMPTY' in before
    assert 'local_room_guard_under_parent_fault=FALSE_ACCEPTED' in before
    assert 'load_under_parent_fault=REJECTED:AccessDeniedException' in after
    assert 'local_room_guard_under_parent_fault=REJECTED:AccessDeniedException' in after
    assert 'checkpoint_preserved=true' in before and 'checkpoint_preserved=true' in after
    total_checks = total_snapshots = lifecycles = 0
    states = []
    assert len(summary['runtime']) == 2
    for run in summary['runtime']:
        kind = run['kind']
        raw = json.loads((root / kind / 'result.json').read_text())
        assert raw['lifecycle'] == 'completed' and raw['passed'] and not raw.get('error') and not raw.get('cleanup_error')
        assert all(raw['checks'].values()) and len(raw['checks']) == run['checks'] == 64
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
    initial = json.loads((root / 'initial-runtime/result.json').read_text())
    assert not initial['passed'] and 'Timed out: match' in initial['error']
    assert initial['script_sha256'] == manifest['initial-runtime/source/scripts/arena_match_recovery_smoke.mjs']
    for filename, field in [('server.log', 'server_log_sha256'), ('commands.log', 'command_log_sha256')]:
        assert initial[field] == manifest['initial-runtime/' + filename]
    assert all(p['exit_code'] == 0 for p in initial['lifecycles']) and len(initial['lifecycles']) == 3
    assert initial['checkpoints']['lobby']['revision'] == 4
    return {'consistent': True, 'manifest_files': len(manifest), 'runtime_checks': total_checks,
            'decoded_checkpoints': total_snapshots, 'state_hashes_independently_recomputed': True,
            'paper_folia_states_equal_except_room_uuid': True, 'successful_runtime_lifecycles': lifecycles,
            'initial_script_failure_retained': True,
            'scope': 'Portable file hashes, independent ASCII room decoding, original lobbies, roster/actions/revisions '
                     'and arena/1 hash recomputation for the two-turn fixture, raw rejection logs and lifecycle records. '
                     'No cluster failover, human, machine power-loss or performance acceptance.'}


if __name__ == '__main__':
    print(json.dumps(audit(sys.argv[1]), indent=2))
