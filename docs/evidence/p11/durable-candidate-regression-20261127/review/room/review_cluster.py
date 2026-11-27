"""Independent replicated-room, canonical design and immutable relay packet review."""
from pathlib import Path
import base64
import copy
import hashlib
import hmac
from review_grid import Reader, sha
from review_clones import document
from review_arena import checkpoint, state_hash, offline_uuid, POSITIONS


def replica(encoded):
    assert 64 <= len(encoded) <= 524288 and sha(encoded[:-32]) == encoded[-32:].hex()
    reader = Reader(encoded[:-32])
    assert (reader.integer(), reader.integer()) == (0x53474152, 1)
    count = reader.integer(); assert 128 <= count <= 32768
    room = checkpoint(reader.take(count))
    assert reader.integer() == 1
    design = document(reader.text())
    reader.end()
    assert design['kind'] == 'ARENA_RULESET'
    meta = design['metadata']
    assert meta['dependencies'] == [] and meta['permissions']['publicRead']
    assert room['reference'] == [meta['id']['value'], meta['version'], meta['hash']]
    assert room['reference'] == ['genesis:arena_ruleset', '1.1.0',
                                '1d8da37a1ee1155b5dbabb14f5b281cbf1f09de2f74cf136141ea4c3bd9e4ada']
    return room, design


def packet(record, secret):
    encoded = base64.b64decode(record['original_packet'], validate=True)
    assert 64 <= len(encoded) <= 8192 and sha(encoded) == record['packet_sha256']
    if secret is not None:
        assert hmac.compare_digest(hmac.digest(secret, encoded[:-32], 'sha256'), encoded[-32:])
    reader = Reader(encoded[:-32])
    assert (reader.integer(), reader.integer(), reader.number('B')) == (0x53474143, 3, 0)
    source, target, authority = [reader.text(True) for _ in range(3)]
    identity, actor = reader.identity(), reader.identity()
    created, expires = reader.long(), reader.long()
    count = reader.number('B'); assert 1 <= count <= 8
    arguments = [reader.text(True) for _ in range(count)]; reader.end()
    assert source != target and {source, target} == {'hub_a', 'hub_b'} and authority == 'runtime_test'
    assert 0 < created < expires and expires - created == 30000
    return dict(id=identity, actor=actor, source=source, target=target, authority=authority,
                created_at_millis=created, expires_at_millis=expires, arguments=arguments)


def review(directory, raw, secret=None):
    directory = Path(directory)
    expected = {'pending': (0, 6, {'red:2': 2}), 'successor': (0, 6, {'red:2': 2}),
                'completed-round': (1, 9, {}), 'ambiguous-commit': (1, 10, {'red:1': 0}),
                'rerouted-retry': (1, 10, {'red:1': 0}), 'duplicate-replay': (1, 10, {'red:1': 0}),
                'before-crash': (1, 10, {'red:1': 0}), 'after-crash': (1, 10, {'red:1': 0})}
    assert set(raw['cluster_checkpoints']) == set(expected)
    players = [offline_uuid(name) for name in ['SgRelaySource', 'SgRelayTarget', 'SgClusterBlue', 'SgClusterPeer']]
    seats = dict(zip(['red:1', 'red:2', 'blue:1', 'blue:2'], players))
    snapshots = {}; values = {}; designs = []
    for name, record in raw['cluster_checkpoints'].items():
        encoded = (directory / record['file']).read_bytes()
        assert len(encoded) == record['bytes'] and sha(encoded) == record['sha256']
        values[name] = encoded
        room, design = replica(encoded); designs.append(design)
        tick, revision, pending = expected[name]
        assert (room['tick'], room['revision'], room['pending']) == (tick, revision, pending), (name, room)
        assert room['id'] == raw['arena_room_id'] and room['host'] == players[0] and room['seats'] == seats
        assert room['started'] and room['points'] == {'blue': 0, 'red': 0}
        positions = copy.deepcopy(POSITIONS)
        if tick == 1: positions['red:2'] = [1, 1]
        assert room['positions'] == positions
        assert room['stateHash'] == state_hash(tick, positions, room['reference'])
        snapshots[name] = room
    assert all(design == designs[0] for design in designs)
    assert values['pending'] == values['successor']
    assert len({values[name] for name in ['ambiguous-commit', 'rerouted-retry', 'duplicate-replay', 'before-crash', 'after-crash']}) == 1
    requests = {name: packet(raw[name], secret) for name in
                ['admission_join', 'admission_expiry', 'ingress_retry', 'uncertain_request']}
    room = raw['arena_room_id']
    for name, request in requests.items():
        assert request['actor'] == players[0 if name == 'uncertain_request' else 1]
        assert request['arguments'] == {'admission_join': ['join', room, '1', 'red:2'],
            'admission_expiry': ['leave', room, '4'], 'ingress_retry': ['match', room],
            'uncertain_request': ['act', room, '1', 'wait']}[name]
        if name != 'uncertain_request': assert request['id'] == raw[name]['request_id']
    assert len({request['id'] for request in requests.values()}) == 4
    for name in ['admission_join', 'admission_expiry']:
        observations = raw[name]['observations']; assert len(observations) == 4
        assert all(row['pending'] == 4 for row in observations)
        seen = [int(row['seen']) for row in observations]
        assert all(a < b for a,b in zip(seen,seen[1:]))
        assert all(1 <= row['polls'] <= 30 and 1 <= row['elapsed_millis'] <= 6000 for row in observations[1:])
    assert 29000 <= raw['admission_expiry']['elapsed_millis'] <= 36000
    assert raw['admission_join']['committed_revision'] == 2
    ingress = raw['ingress_retry']
    assert (ingress['flood_frames'], ingress['first_carrier_pending'],
            ingress['total_pending_with_other_carrier'], ingress['rejection_warnings']) == (2000, 16, 17, 1)
    assert len(ingress['observations']) == 4
    assert all(row['pending'] == 64 for row in ingress['observations'])  # Four hub_a carriers, 16 permits each.
    seen = [int(row['seen']) for row in ingress['observations']]
    assert all(a < b for a,b in zip(seen,seen[1:]))
    assert all(1 <= row['polls'] <= 30 and 1 <= row['elapsed_millis'] <= 6000 for row in ingress['observations'][1:])
    return dict(passed=True, snapshots=snapshots, snapshot_count=8, design_hashes=8,
                packets=requests, packet_count=4, hmac_verified_locally=secret is not None,
                state_hashes_independently_recomputed=True,
                normalized_snapshots={name:{k:v for k,v in value.items() if k not in ['id','file_sha256']}
                                      for name,value in snapshots.items()})
