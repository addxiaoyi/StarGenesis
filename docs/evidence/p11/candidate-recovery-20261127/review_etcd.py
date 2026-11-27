"""Independent review of recorded production-store commands and binary snapshots.

This does not re-run etcd or independently observe HTTP transaction contents.
Lease/token replacement and authoritative HTTP comparisons remain harness checks.
"""
from pathlib import Path
import base64
import copy
import json
import uuid
from review_arena import checkpoint, state_hash, POSITIONS
from review_clones import document
from review_grid import sha

BASE = Path(__file__).resolve().parent


def trace(path):
    lines = path.read_text().splitlines()
    assert lines.pop(0) == 'READY' and len(lines) % 2 == 0
    records = []
    for index in range(0, len(lines), 2):
        command, response = lines[index:index + 2]
        assert command.startswith('> ') and (response == 'OK' or response.startswith(('OK ', 'ERROR ')))
        records.append((command[2:], response))
    assert records[-1] == ('CLOSE', 'OK')
    return records


def successful_response(records, prefix):
    return [response for command, response in records if command.startswith(prefix)]


def review_store(root):
    result = json.loads((root / 'result.json').read_text())
    assert result['passed'] and len(result['checks']) == 16 and all(result['checks'].values())
    assert [f['action'] for f in result['faults']] == [
        'partition', 'heal', 'drop-room-response', 'lose-quorum', 'restore-quorum', 'stop-member']
    a, b = [trace(root / (name + '.probe.log')) for name in ['hub_a', 'hub_b']]
    designs = {}
    for path in (root / 'hub_a-published').rglob('*.json'):
        doc = document(path.read_bytes())
        meta = doc['metadata']; identity = meta['id']['value']
        assert identity not in designs
        assert path.parent.name == sha(identity.encode())
        assert path.name == meta['version'] + '-' + meta['hash'] + '.json'
        designs[identity] = doc
    assert set(designs) == {'cluster:leaf', 'cluster:middle', 'cluster:root'}
    for identity, dependency in [('leaf', None), ('middle', 'leaf'), ('root', 'middle')]:
        meta = designs['cluster:' + identity]['metadata']
        expected = [] if dependency is None else [dict(id=dict(value='cluster:' + dependency),
                    version='1.0.0', hash=designs['cluster:' + dependency]['metadata']['hash'])]
        assert meta['dependencies'] == expected
        assert meta['version'] == '1.0.0' and meta['author'] == str(uuid.UUID(int=1))
    rule = designs['cluster:root']
    assert (rule['width'], rule['height'], rule['durationSteps'], rule['unitBudget']) == (16, 16, 1200, 4)
    assert rule['layout'] == dict(obstacles=[dict(x=6, y=6), dict(x=9, y=9)],
        objectives=[dict(x=8, y=7), dict(x=7, y=8)],
        teams=[dict(id='red', spawns=[dict(x=0, y=0), dict(x=0, y=1)]),
               dict(id='blue', spawns=[dict(x=15, y=15), dict(x=15, y=14)])])
    assert rule['victory'] == dict(combination='ALL', conditions=[
        dict(metric='CONTROLLED_OBJECTIVES', threshold=1), dict(metric='OBJECTIVE_POINTS', threshold=3)])
    reference = ['cluster:root', '1.0.0', rule['metadata']['hash']]
    snapshots = []
    for records in [a, b]:
        group = []
        for command, response in records:
            if command.startswith('SNAPSHOT '):
                assert response.startswith('OK ')
                decoded = checkpoint(base64.b64decode(response[3:], validate=True))
                assert decoded['id'] == command.split()[1]
                group.append(decoded)
        assert len(group) == 2
        snapshots.append(group)
    (before, recovered), (successor, stale) = snapshots
    assert before == successor
    assert (before['tick'], before['revision'], before['pending']) == (0, 6, {'red:1': 2})
    assert (recovered['tick'], recovered['revision'], recovered['pending']) == (1, 10, {'red:1': 0})
    assert (stale['tick'], stale['revision'], stale['pending']) == (1, 9, {})
    seats = {seat: str(uuid.UUID(int=index)) for index, seat in enumerate(['red:1', 'red:2', 'blue:1', 'blue:2'], 1)}
    for group in snapshots:
        for value in group:
            assert value['reference'] == reference and value['started']
            assert value['id'] == before['id'] and value['host'] == seats['red:1'] and value['seats'] == seats
            positions = copy.deepcopy(POSITIONS)
            if value['tick'] == 1: positions['red:1'] = [1, 0]
            assert value['positions'] == positions and value['points'] == {'blue': 0, 'red': 0}
            assert value['stateHash'] == state_hash(value['tick'], positions, reference)
    assert successful_response(a, 'ACT ') == [
        'OK', 'ERROR IOException etcd returned HTTP 503',
        'ERROR IOException Arena cluster ownership is unavailable', 'OK',
        'ERROR IOException etcd request did not complete within its bounded deadline', 'OK']
    assert successful_response(b, 'ACT ') == ['OK', 'OK', 'OK',
        'ERROR IOException etcd request did not complete within its bounded deadline']
    assert successful_response(b, 'GUARD') == ['ERROR IOException Arena cluster ownership is unavailable']
    assert successful_response(a, 'DELETE ') == ['OK']
    assert b[-2] == ('POLL', 'OK hub_b|true|0')
    assert any(command == 'POLL' and response.startswith('ERROR IOException ') for command, response in b)
    return dict(passed=True, checks=16, snapshots=4, design_hashes=3,
                state_hashes_recomputed=4, recovered_pending_action_preserved=True,
                stale_writer_rejected=True, deleted_room_absent_on_successor=True,
                normalized_snapshots=[{k: v for k, v in item.items() if k not in ['id', 'file_sha256']}
                                      for group in snapshots for item in group])


def review_read(root):
    result = json.loads((root / 'result.json').read_text())
    assert result['passed'] and len(result['checks']) == 7 and all(result['checks'].values())
    records = trace(root / 'hub_a.probe.log')
    assert successful_response(records, 'GUARD') == ['OK', result['quorum_guard_error'], result['second_guard_error'], 'OK']
    assert result['empty_transaction_control']['succeeded'] is True
    assert 0 <= result['seconds_from_acquisition_start_to_quorum_guard'] < 3
    assert 1 < result['quorum_guard_seconds'] < 5
    assert result['quorum_guard_error'] == 'ERROR IOException etcd request did not complete within its bounded deadline'
    assert result['second_guard_error'] == 'ERROR IOException Arena cluster ownership is unavailable'
    polls = successful_response(records, 'POLL')
    assert polls[0] == polls[-1] == 'OK hub_a|true|0' and 'OK hub_a|false|0' in polls
    assert [f['action'] for f in result['faults']] == ['lose-quorum', 'restore-quorum', 'restore-quorum']
    return dict(passed=True, checks=7, guard_responses=4, empty_transaction_negative_control=True,
                ownership_revocation_and_recovery_observed=True,
                new_lease_and_token_verified_by_runtime_harness_only=True)


def main():
    reports = {}
    for version in ['21', '25']:
        for case, reviewer in [('store', review_store), ('read', review_read)]:
            name = f'etcd-{case}-java{version}'
            reports[name] = reviewer(BASE / name)
            (BASE / name / 'independent-review.json').write_text(json.dumps(reports[name], indent=2) + '\n')
    assert reports['etcd-store-java21']['normalized_snapshots'] == reports['etcd-store-java25']['normalized_snapshots']
    summary = dict(passed=True, reports=reports, checks=46, snapshots=8, design_hashes=6,
                   equivalent_snapshots_across_jdks=4,
                   limitations=['Trace and binary-state verification only; no independent HTTP capture.',
                                'No Minecraft cluster runtime, endurance, physical power-loss or performance acceptance.'])
    (BASE / 'independent-etcd-review.json').write_text(json.dumps(summary, indent=2) + '\n')
    print(json.dumps({k: v for k, v in summary.items() if k != 'reports'}, indent=2))


if __name__ == '__main__': main()
