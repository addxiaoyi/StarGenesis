"""Independently validate local settlement runtime replies and persisted proposals."""
from pathlib import Path
import hashlib
import json
import re
import settlement_review


def review(directory):
    directory = Path(directory)
    raw = json.loads((directory / 'result.json').read_text())
    assert raw['passed'] and raw['lifecycle'] == 'completed' and not raw.get('error') and not raw.get('cleanup_error')
    assert len(raw['checks']) == 31 and all(v is True for v in raw['checks'].values())
    assert hashlib.sha256((directory / 'server.log').read_bytes()).hexdigest() == raw['server_log_sha256']
    config = (directory / 'plugins/StarGenesis/config.yml').read_text()
    assert re.search(r'^  allow-real-settlement: false$', config, re.M)
    log = (directory / 'server.log').read_text()
    assert 'Could not pass event' not in log and 'Unhandled exception executing command' not in log
    lives = raw['lifecycles']
    assert len(lives) == len({r['pid'] for r in lives}) == 4
    assert all(r['ready'] and r['exit_code'] == 0 and r['signal'] is None for r in lives)
    assert sum('StarGenesis ready |' in line and 'real-settlement=disabled' in line for line in log.splitlines()) == 4
    decoded = settlement_review.review(directory / 'plugins/StarGenesis', raw)
    return {'passed': True, 'checks': 31, 'lifecycles': 4, 'decoded': decoded}


if __name__ == '__main__':
    import sys
    print(json.dumps(review(sys.argv[1]), indent=2))
