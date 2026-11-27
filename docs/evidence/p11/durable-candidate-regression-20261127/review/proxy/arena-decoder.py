"""Independent ASCII fixture decoder and exact two-turn room-state verification."""
from pathlib import Path
import hashlib
import json
import struct
import uuid

RULE_HASH = '1d8da37a1ee1155b5dbabb14f5b281cbf1f09de2f74cf136141ea4c3bd9e4ada'
POSITIONS = {'red:1': [0, 0], 'red:2': [0, 1], 'blue:1': [15, 15], 'blue:2': [15, 14]}


def offline_uuid(name):
    digest = bytearray(hashlib.md5(('OfflinePlayer:' + name).encode()).digest())
    digest[6] = (digest[6] & 15) | 48
    digest[8] = (digest[8] & 63) | 128
    return str(uuid.UUID(bytes=bytes(digest)))


class Reader:
    def __init__(self, value):
        self.value, self.offset = value, 0

    def take(self, size):
        assert 0 <= size <= len(self.value) - self.offset
        result = self.value[self.offset:self.offset + size]
        self.offset += size
        return result

    def number(self, fmt):
        return struct.unpack(fmt, self.take(struct.calcsize(fmt)))[0]

    def text(self):
        size = self.number('>H')
        assert size <= 512
        return self.take(size).decode('ascii')

    def identity(self):
        return str(uuid.UUID(bytes=self.take(16)))

    def mapping(self, maximum, value):
        count = self.number('>B')
        assert count <= maximum
        result = {}
        for _ in range(count):
            key = self.text()
            assert key not in result
            result[key] = value()
        return result


def checkpoint(encoded):
    assert 128 <= len(encoded) <= 32768
    assert hashlib.sha256(encoded[:-32]).digest() == encoded[-32:]
    data = Reader(encoded[:-32])
    format = data.number('>i'); assert format == 2
    identity, host = data.identity(), data.identity()
    reference = [data.text(), data.text(), data.take(32).hex()]
    started = data.number('>B'); assert started in [0, 1]
    seats = data.mapping(64, data.identity)
    pending = data.mapping(64, lambda: data.number('>B'))
    tick, state_hash = data.number('>q'), data.take(32).hex()
    positions = data.mapping(64, lambda: [data.number('>i'), data.number('>i')])
    scores = data.mapping(8, lambda: data.number('>q'))
    revision = data.number('>q')
    assert data.offset == len(data.value)
    return {'file_sha256': hashlib.sha256(encoded).hexdigest(), 'id': identity, 'host': host, 'reference': reference,
            'format': format, 'revision': revision, 'started': bool(started), 'seats': seats, 'pending': pending,
            'tick': tick, 'stateHash': state_hash, 'positions': positions, 'points': scores}


def state_hash(tick, positions):
    # The fixture never approaches objectives or victory. Both teams retain zero scores and no control.
    value = bytearray()
    def num(fmt, *items): value.extend(struct.pack(fmt, *items))
    def text(item):
        raw = item.encode('ascii'); num('>H', len(raw)); value.extend(raw)
    for item in ['arena/1', 'genesis:arena_ruleset', '1.1.0', RULE_HASH]: text(item)
    num('>qqii', 1200, tick, 16, 16)
    num('>i', 2)
    for x, y in [(6, 6), (9, 9)]: num('>ii', x, y)
    num('>ii', 1, 2)  # ALL and two conditions.
    num('>iiii', 0, 1, 1, 3)  # CONTROLLED_OBJECTIVES >= 1, OBJECTIVE_POINTS >= 3.
    num('>ii', 0, 0)  # ACTIVE, no winners.
    num('>i', 4)
    for unit, (x, y) in sorted(positions.items()):
        text(unit); text(unit.split(':')[0]); num('>ii', x, y)
    num('>i', 2)
    for team in ['blue', 'red']:
        text(team); num('>iq', 0, 0)
    num('>i', 2)
    for x, y in [(8, 7), (7, 8)]: num('>iiB', x, y, 0)
    return hashlib.sha256(value).hexdigest()


def review(directory, raw):
    directory = Path(directory)
    players = [offline_uuid(name) for name in ['SgMatchHost', 'SgMatchRed', 'SgMatchBlue', 'SgMatchPeer', 'SgMatchWatch']]
    assert raw['players'] == players
    seats = dict(zip(['red:1', 'red:2', 'blue:1', 'blue:2'], players[:4]))
    snapshots = {p.stem: checkpoint(p.read_bytes()) for p in (directory / 'room-checkpoints').glob('*.match')}
    expected = {'lobby': (0, 4, False, {}),
                'storage_room-directory_repaired': (0, 4, False, {}),
                'storage_room-file_repaired': (0, 4, False, {}),
                'storage_readable-link_repaired': (0, 4, False, {}),
                'storage_dangling-link_repaired': (0, 4, False, {}),
                'storage_readable-directory-link_repaired': (0, 4, False, {}),
                'storage_dangling-directory-link_repaired': (0, 4, False, {}),
                'started': (0, 5, True, {}),
                'before_partial_crash': (0, 7, True, {'red:1': 0, 'red:2': 0}),
                'committed_turn': (1, 9, True, {}),
                'before_timeout_fault': (1, 10, True, {'red:1': 2}),
                'recovered_after_timeout_fault': (2, 13, True, {})}
    assert set(snapshots) == set(expected) == set(raw['checkpoints'])
    for name, decoded in snapshots.items():
        tick, revision, started, pending = expected[name]
        assert decoded['id'] == raw['room_id'] and decoded['host'] == players[0]
        assert decoded['reference'] == ['genesis:arena_ruleset', '1.1.0', RULE_HASH]
        assert decoded['seats'] == seats and decoded['points'] == {'blue': 0, 'red': 0}
        assert (decoded['tick'], decoded['revision'], decoded['started'], decoded['pending']) == (tick, revision, started, pending)
        positions = dict(POSITIONS)
        if tick == 2: positions['red:1'] = [1, 0]
        assert decoded['positions'] == positions
        assert decoded['stateHash'] == state_hash(tick, positions)
        recorded = {key: item for key, item in decoded.items() if key not in ['id', 'host', 'reference']}
        assert recorded == raw['checkpoints'][name]
    lobby_hash = snapshots['lobby']['file_sha256']
    assert all(snapshots[name]['file_sha256'] == lobby_hash for name in snapshots if name.startswith('storage_'))
    assert raw['storage_access'] == {'original_checkpoint': lobby_hash, 'faults': [
        {'name': 'room-directory', 'mode': '600', 'checkpoint_after': lobby_hash},
        {'name': 'room-file', 'mode': '0', 'checkpoint_after': lobby_hash}]}
    return {'snapshots': snapshots, 'snapshot_count': len(snapshots), 'state_hashes_independently_recomputed': True,
            'final_tick': 2, 'final_revision': 13,
            'scope': 'Independent ASCII binary decode, checksum, exact roster/revision/pending actions and '
                     'arena/1 state hashes for the fixed two-turn fixture. Live original files are compared to fault '
                     'snapshots by the harness. No cluster takeover, human or physical power-loss acceptance.'}
