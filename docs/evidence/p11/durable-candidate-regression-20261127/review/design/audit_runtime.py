"""Portable validation of real-server replies, final state, public trust and signed artifacts."""
import hashlib
import json
from pathlib import Path
import review_runtime
import review_archive


def audit(directory):
    directory = Path(directory)
    mode = directory.name.split('-')[0]
    raw = json.loads((directory / 'result.json').read_text())
    assert raw['passed'] and raw['lifecycle'] == 'completed' and not raw.get('error') and not raw.get('cleanup_error')
    count = 140 if mode == 'review' else 36
    assert all(raw['checks'].values()) and len(raw['checks']) == count
    lifecycles = raw['restarts'] if mode == 'review' else raw['lifecycles']
    assert len(lifecycles) == (3 if mode == 'review' else 2)
    assert len({r['pid'] for r in lifecycles}) == len(lifecycles)
    assert all(r['ready'] and r['exit_code'] == 0 and not r.get('signal') for r in lifecycles)
    for name, field in [('server.log', 'server_log_sha256'), ('commands.log', 'command_log_sha256')]:
        assert hashlib.sha256((directory / name).read_bytes()).hexdigest() == raw[field]
    server = (directory / 'server.log').read_text(); commands = (directory / 'commands.log').read_text()
    assert sum('StarGenesis ready |' in line and 'real-settlement=disabled' in line for line in server.splitlines()) == len(lifecycles)
    assert 'allow-real-settlement: false' in (directory / 'config.yml').read_text()
    assert 'Could not pass event' not in server and 'Unhandled exception executing command' not in server
    decoded = (review_runtime if mode == 'review' else review_archive).review(directory, raw)
    assert decoded == json.loads((directory / 'independent-review.json').read_text())
    if mode == 'review':
        assert raw['trust_storage_access_checks'] and raw['review_storage_access_checks'] and raw['published_storage_access_checks']
        assert server.count('Design signing operation failed:') >= 35
        assert 'Design signing operation failed: Cannot read trusted publisher key' in server
        for prefix in ['竞技规则集审核未通过：', '竞技规则集审核未完成：']:
            assert prefix + 'Cannot read trusted arena reviewer key' in commands
            assert prefix + 'No trusted Ed25519 key is pinned for this reviewer' in commands
        assert server.count('Arena review archive could not be read; no decision state is available.') >= 10
        assert 'Unknown arena review decision.' not in server
        assert 'No persisted arena approval exists for this candidate' not in server
        assert commands.count('Arena review queue could not be read; no candidate state is available.') >= 5
        assert commands.count('无法读取竞技规则集发布目录：') == 10
        assert 'Published release identity does not match its path' in server
    return {'checks': count, 'lifecycles': len(lifecycles), 'decoded': decoded}
