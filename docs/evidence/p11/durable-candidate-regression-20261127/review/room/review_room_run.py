"""Independent review of local-room runtime evidence and the fixed two-turn state."""
from pathlib import Path
import argparse
import hashlib
import json
import sys
sys.dont_write_bytecode = True
from room_review import review as decode


def review(directory):
    directory = Path(directory)
    raw = json.loads((directory / 'result.json').read_text())
    assert raw['lifecycle'] == 'completed' and raw['passed'] and not raw.get('error') and not raw.get('cleanup_error')
    assert raw['plugin_sha256'] == '35b7d40222afbdc1b651bbd97e84dcaac0f5e1c00e077282b0a55364a5402512'
    assert all(v is True for v in raw['checks'].values()) and len(raw['checks']) == 68
    for name, field in [('server.log', 'server_log_sha256'), ('commands.log', 'command_log_sha256')]:
        assert hashlib.sha256((directory / name).read_bytes()).hexdigest() == raw[field]
    lives = raw['lifecycles']
    assert len(lives) == len({r['pid'] for r in lives}) == 8 and all(r['ready'] for r in lives)
    assert sum(r['signal'] == 'SIGKILL' for r in lives) == 3
    assert sum(r['exit_code'] == 0 and r['signal'] is None for r in lives) == 5
    commands = (directory / 'commands.log').read_text()
    server = (directory / 'server.log').read_text()
    assert server.count('Cannot restore arena rooms:') == 2
    assert commands.count('竞技房间未保存，旧状态仍有效：Arena match checkpoint path is not a directory') >= 4
    assert commands.count('竞技房间未能恢复：') >= 6
    assert raw['timeout_write_failures'] >= 3 and server.count('Arena turn timeout was not committed for') >= 3
    assert 'SGINPUT blocked-local-action | 竞技请求过于频繁或队列繁忙' in server
    assert 'SGINPUT blocked-peer-action | RETRY' in server
    assert 'Could not pass event' not in server and 'Unhandled exception executing command' not in server
    assert 'allow-real-settlement: false' in (directory / 'plugins/StarGenesis/config.yml').read_text()
    assert json.loads((directory / 'final-directory.json').read_text())['room_files'] == []
    decoded = decode(directory, raw)
    return {'passed': True, 'kind': raw['kind'], 'checks': len(raw['checks']),
            'lifecycles': len(lives), 'intentional_sigkills': 3, 'decoded': decoded}


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('directory', type=Path)
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    result = review(args.directory)
    args.output.write_text(json.dumps(result, indent=2) + '\n')
    print(json.dumps({key: result[key] for key in ['passed', 'kind', 'checks', 'lifecycles', 'intentional_sigkills']}))
