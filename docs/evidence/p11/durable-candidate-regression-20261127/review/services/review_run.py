"""Portable raw-log and persisted-record review for one current-candidate service run."""
from pathlib import Path
import argparse
import hashlib
import json
import re
import sys
sys.dont_write_bytecode = True
import ecology_review
import settlement_review
import sdk_review


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def review(directory, mode):
    directory = Path(directory)
    raw = json.loads((directory / 'result.json').read_text())
    assert raw['passed'] and raw['lifecycle'] == 'completed'
    assert not raw.get('error') and not raw.get('cleanup_error')
    assert all(v is True for v in raw['checks'].values())
    assert len(raw['checks']) == {'settlement': 31, 'ecology': 76, 'sdk': 117}[mode]
    assert sha(directory / 'server.log') == raw['server_log_sha256']
    config = (directory / 'plugins/StarGenesis/config.yml').read_text()
    assert re.search(r'^  allow-real-settlement: false$', config, re.M)
    log = (directory / 'server.log').read_text()
    assert 'Could not pass event' not in log and 'Unhandled exception executing command' not in log
    assert all('real-settlement=disabled' in line for line in log.splitlines() if 'StarGenesis ready |' in line)
    lives = raw['lifecycles']
    assert len({row['pid'] for row in lives}) == len(lives)
    if mode in ['settlement', 'sdk']:
        assert len(lives) == (4 if mode == 'settlement' else 17)
        assert all(row['ready'] and row['exit_code'] == 0 and row['signal'] is None for row in lives)
        assert sum('StarGenesis ready |' in line for line in log.splitlines()) == len(lives)
        decoded = (settlement_review.review(directory / 'plugins/StarGenesis', raw)
                   if mode == 'settlement' else sdk_review.review(directory, raw))
    else:
        assert len(lives) == 12 and raw['storage_access_checks']
        ready = [r for r in lives if r['ready']]
        rejected = [r for r in lives if r.get('plugin_rejected')]
        assert len(ready) == len(rejected) == 6
        assert all(r['exit_code'] == 0 and r['signal'] is None for r in rejected)
        assert all(r['signal'] == 'SIGKILL' and r['exit_code'] is None for r in ready[-5:-1])
        assert ready[0]['exit_code'] == ready[-1]['exit_code'] == 0
        assert ready[0]['signal'] is ready[-1]['signal'] is None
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
        assert sha(directory / 'commands.log') == raw['command_log_sha256']
        assert log.count('StarGenesis startup rejected: Cannot restore shared ecology checkpoints') == 6
        assert sum('StarGenesis ready |' in line for line in log.splitlines()) == 6
        assert log.count('Shared ecology state was not committed:') >= fault['attempts'] + 20
        assert (directory / 'commands.log').read_text().count('共享生态未保存，旧状态仍有效') >= fault['attempts'] + 20
        group_directory = directory / 'plugins/StarGenesis/ecology-groups'
        assert group_directory.is_dir()
        assert sorted(p.name for p in group_directory.iterdir()) == ['.observed-empty.json']
        assert json.loads((group_directory / '.observed-empty.json').read_text())['observed_entries'] == []
        decoded = ecology_review.review(directory, raw)
    return {'mode': mode, 'kind': raw['kind'], 'consistent': True, 'checks': len(raw['checks']),
            'lifecycles': len(lives), 'clean_exits': sum(r['exit_code'] == 0 for r in lives),
            'intentional_sigkills': sum(r['signal'] == 'SIGKILL' for r in lives),
            'decoded': decoded}


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('directory', type=Path)
    parser.add_argument('--mode', required=True, choices=['ecology', 'settlement', 'sdk'])
    parser.add_argument('--output', type=Path)
    args = parser.parse_args()
    result = review(args.directory, args.mode)
    if args.output:
        args.output.write_text(json.dumps(result, ensure_ascii=False, indent=2) + '\n')
    print(json.dumps({key: value for key, value in result.items() if key != 'decoded'}, indent=2))
