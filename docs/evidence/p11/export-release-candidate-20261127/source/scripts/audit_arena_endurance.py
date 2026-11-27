#!/usr/bin/env python3
"""Read-only verification of portable arena takeover traces; no servers or private keys required."""
import argparse
import base64
import hashlib
import json
from pathlib import Path
import re

from arena_cluster_endurance import checkpoint


def require(condition, message):
    if not condition:
        raise ValueError(message)


def decode(value):
    require(isinstance(value, str) and len(value) <= 44_000, 'Invalid checkpoint encoding')
    raw = base64.b64decode(value, validate=True)
    return raw, checkpoint(raw)


def audit(result, expected_plugin, minimum_rounds=60):
    # The independent binary decoder uses assertions for structural bounds.
    require(__debug__, 'Run this auditor without Python optimization')
    require(re.fullmatch(r'[0-9a-f]{64}', expected_plugin), 'Expected plugin SHA-256 is required')
    require(result['plugin_sha256'] == expected_plugin, 'Plugin SHA-256 differs')
    require(result['lifecycle'] == 'completed' and result['passed'] is True, 'Run is not complete and passing')
    require(result.get('current_round') is None and result.get('room_deleted') is True,
            'Incomplete round or final deletion')
    rounds = result['rounds']
    require(1 <= minimum_rounds <= len(rounds) == result['rounds_requested'] <= 120, 'Insufficient completed rounds')
    _, baseline = decode(result['baseline_checkpoint'])
    require(baseline['id'] == result['room_id'] and baseline['tick'] == 0
            and baseline['revision'] == 5 and not baseline['pending'], 'Invalid starting checkpoint')
    require(baseline['seats'] == {
        'red:1': '00000000-0000-0000-0000-000000000001',
        'red:2': '00000000-0000-0000-0000-000000000002',
        'blue:1': '00000000-0000-0000-0000-000000000003',
        'blue:2': '00000000-0000-0000-0000-000000000004'}, 'Unexpected fixture roster')
    require(baseline['host'] == baseline['seats']['red:1'], 'Unexpected fixture host')
    fixed = ('id', 'host', 'reference', 'seats', 'positions', 'scores')
    previous = baseline
    expected_faults, crashes, durations = [], set(), []
    counts = {'partition': 0, 'lost_commit_response_then_partition': 0, 'owned_probe_crash': 0}
    previous_finish = result['started_at']
    for index, record in enumerate(rounds):
        label = f'Round {index}'
        old, new = ('hub_a', 'hub_b') if index % 2 == 0 else ('hub_b', 'hub_a')
        require(record['index'] == index and record['passed'] is True, label + ': missing or failed round')
        require((record['old_owner'], record['new_owner']) == (old, new), label + ': ownership discontinuity')
        crash = index % 10 == 9
        lost = index % 3 == 2 and not crash
        fault = 'owned_probe_crash' if crash else 'lost_commit_response_then_partition' if lost else 'partition'
        require(record['fault'] == fault, label + ': missing scheduled fault')
        counts[fault] += 1
        if crash:
            require(record['crashed_pid'] not in crashes, label + ': repeated crashed process')
            crashes.add(record['crashed_pid'])
        else:
            if lost:
                expected_faults.append(('drop-room-response', old))
            expected_faults.extend([('partition', old), ('heal', old)])
        require(previous_finish <= record['started_at'] <= record['finished_at'] <= result['finished_at'],
                label + ': invalid time coverage')
        require(0 < record['takeover_seconds'] <= record['finished_at'] - record['started_at'],
                label + ': invalid takeover duration')
        durations.append(record['takeover_seconds'])
        previous_finish = record['finished_at']
        _, before = decode(record['pending_checkpoint'])
        raw, after = decode(record['completed_checkpoint'])
        require(hashlib.sha256(raw).hexdigest() == record['checkpoint_sha256'], label + ': checkpoint hash differs')
        submitted = 2 if lost else 1
        pending = {'red:1': 0, 'red:2': 0} if lost else {'red:1': 0}
        require(before['tick'] == index and before['revision'] == 5 + 4 * index + submitted
                and before['pending'] == pending, label + ': committed pending inputs differ')
        require(before['state_hash'] == previous['state_hash'], label + ': pending action advanced simulation')
        require(after['tick'] == record['tick'] == index + 1
                and after['revision'] == record['revision'] == 5 + 4 * (index + 1)
                and not after['pending'], label + ': turn advanced incorrectly')
        for field in fixed:
            require(before[field] == after[field] == baseline[field], label + ': changed ' + field)
        previous = after
    require([(event['action'], event['server']) for event in result['faults']] == expected_faults,
            'Fault control history differs from the scheduled rounds')
    probes = result['probes']
    require(len(probes) == 2 + len(crashes) and len({p['pid'] for p in probes}) == len(probes),
            'Incomplete probe process accounting')
    require(crashes <= {p['pid'] for p in probes}, 'Missing crashed probe')
    for probe in probes:
        require(not probe.get('error') and probe['exit_code'] == (-9 if probe['pid'] in crashes else 0),
                'Unexpected probe shutdown')
    members = result['members']
    require(len(members) == 3 and len({p['pid'] for p in members}) == 3
            and {p['pid'] for p in members} == {p['pid'] for p in result['cluster']['members']}
            and all(p['exit_code'] in (0, -15) for p in members) and not result.get('cleanup_error'),
            'Incomplete etcd process cleanup')
    require(result['cluster']['tls_directory'] and len(result['cluster']['endpoints']) == 2
            and all(re.fullmatch(r'https://127\.0\.0\.1:\d+', endpoint)
                    for endpoint in result['cluster']['endpoints'].values()), 'Missing local mutual TLS cluster metadata')
    return {'consistent': True, 'plugin_sha256': expected_plugin, 'rounds': len(rounds), 'faults': counts,
            'final_tick': previous['tick'], 'final_revision': previous['revision'],
            'takeover_seconds_max': max(durations), 'owned_process_exit_records': len(probes) + len(members),
            'scope': 'Validates recorded checkpoint integrity, continuity, scheduled faults and process exit records. '
                     'Does not contact etcd, re-run the simulation or prove human, machine-power-loss or performance acceptance.'}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--result', type=Path, required=True)
    parser.add_argument('--expected-plugin-sha256', required=True)
    parser.add_argument('--minimum-rounds', type=int, default=60)
    parser.add_argument('--output', type=Path)
    args = parser.parse_args()
    try:
        require(args.result.stat().st_size <= 2_000_000, 'Result exceeds the bounded trace size')
        raw = args.result.read_bytes()
        report = audit(json.loads(raw), args.expected_plugin_sha256, args.minimum_rounds)
        report['result_sha256'] = hashlib.sha256(raw).hexdigest()
    except (ValueError, AssertionError, KeyError, TypeError, OSError) as failure:
        report = {'consistent': False, 'error': str(failure)}
    encoded = json.dumps(report, indent=2) + '\n'
    if args.output:
        with args.output.open('x') as output:
            output.write(encoded)
    print(encoded, end='')
    return 0 if report['consistent'] else 1


if __name__ == '__main__':
    raise SystemExit(main())
