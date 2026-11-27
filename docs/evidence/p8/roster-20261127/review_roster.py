"""Independent review of synthetic query checkpoints and exact rendered viewports."""
from pathlib import Path
import hashlib
import json
import re
import struct
import sys
import uuid
import zipfile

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



def state_hash(reference, positions, teams):
    value = bytearray()
    def num(fmt, *items): value.extend(struct.pack(fmt, *items))
    def text(item):
        raw = item.encode('ascii'); num('>H', len(raw)); value.extend(raw)
    for item in ['arena/1', *reference]: text(item)
    num('>qqii', 16, 0, 128, 128)
    num('>i', 0)  # No obstacles.
    num('>iiii', 0, 1, 0, 1)  # ANY, one CONTROLLED_OBJECTIVES >= 1 condition.
    num('>ii', 0, 0)  # ACTIVE, no winners.
    num('>i', 64)
    for unit, (x, y) in sorted(positions.items()):
        text(unit); text(unit.split(':')[0]); num('>ii', x, y)
    num('>i', 8)
    for team in teams: text(team); num('>iq', 0, 0)
    num('>iiiB', 1, 119, 127, 0)  # One unoccupied objective.
    return hashlib.sha256(value).hexdigest()


def review_queries(directory):
    directory = Path(directory)
    result = json.loads((directory / 'result.json').read_text())
    assert result['passed'] and not result.get('error') and all(result['checks'].values())
    assert all(s['exit_code'] == 0 for s in result['servers'].values())
    query = result['arena_query_views']
    teams = ['t' + str(i) + 'x' * 22 for i in range(8)]
    positions = {team + ':' + str(unit + 1): [120 + unit, 120 + index]
                 for index, team in enumerate(teams) for unit in range(8)}
    reference = ['n' * 32 + ':' + 'd' * 95, '999999.999999.999999',
                 '1a36733c6ee789c4f1ec7623ff1687be94a8d8d21c65667f7a4c6173e07a2d71']
    expected_hash = state_hash(reference, positions, teams)
    ids = [str(uuid.UUID(int=10000 + i)) for i in range(256)]
    with zipfile.ZipFile(directory / 'checkpoints.zip') as archive:
        assert sorted(archive.namelist()) == [identity + '.match' for identity in ids]
        for i, identity in enumerate(ids):
            name = identity + '.match'
            decoded = checkpoint(archive.read(name))
            assert decoded['file_sha256'] == query['checkpoints'][name]
            assert decoded['id'] == identity and decoded['host'] == str(uuid.UUID(int=20000 + i))
            assert decoded['reference'] == reference
            assert decoded['tick'] == 0 and not decoded['started'] and decoded['pending'] == {}
            expected_seats = {slot: str(uuid.UUID(int=20255 if n == 0 else 30000 + n))
                              for n, slot in enumerate(sorted(positions))} if i == 255 else {}
            assert decoded['seats'] == expected_seats
            assert decoded['revision'] == len(expected_seats)
            assert decoded['positions'] == positions and decoded['points'] == dict.fromkeys(teams, 0)
            assert decoded['stateHash'] == expected_hash
    assert len(query['pages']) == 32
    for page, row in enumerate(query['pages'], 1):
        text = row['text']
        assert row['page'] == page and row['utf8_bytes'] == len(text.encode()) <= 4096
        assert '输出已截断' not in text and text.startswith(f'竞技房间 {page}/32\n')
        assert re.findall(r'[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}', text) == ids[(page-1)*8:page*8]
        assert len(text.splitlines()) == 9
        assert all(reference[0] + '@' + reference[1] in line for line in text.splitlines()[1:])
    assert len(query['corners']) == 2
    for corner in query['corners']:
        x, y, text = corner['x'], corner['y'], corner['text']
        left, top = min(123, max(0, x-2)), min(125, max(0, y-1))
        assert len(text.encode()) <= 4096 and '输出已截断' not in text
        assert f'视窗 x={left}..{left+4} y={top}..{top+2}' in text
        occupied = {tuple(p): 'ACDEFGHI'[teams.index(unit.split(':')[0])] for unit, p in positions.items()}
        rows = [''.join(occupied.get((xx, yy), 'o' if (xx, yy) == (119, 127) else '.')
                        for xx in range(left, left+5)) for yy in range(top, top+3)]
        assert text.splitlines()[1:4] == rows
        assert 'hash ' + expected_hash[:12] in text
    for i, team in enumerate(teams): assert 'ACDEFGHI'[i] + '=' + team in query['legend']
    return dict(consistent=True, checkpoints=256, recomputed_state_hash=expected_hash,
                pages=32, max_page_bytes=max(p['utf8_bytes'] for p in query['pages']),
                corners=2, teams=8, runtime_checks=len(result['checks']))



RULE_HASH = '1d8da37a1ee1155b5dbabb14f5b281cbf1f09de2f74cf136141ea4c3bd9e4ada'
POSITIONS = {'red:1': [0, 0], 'red:2': [0, 1], 'blue:1': [15, 15], 'blue:2': [15, 14]}


def offline_uuid(name):
    digest = bytearray(hashlib.md5(('OfflinePlayer:' + name).encode()).digest())
    digest[6] = (digest[6] & 15) | 48
    digest[8] = (digest[8] & 63) | 128
    return str(uuid.UUID(bytes=bytes(digest)))



def starter_hash(tick, positions):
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


def review(directory):
    directory = Path(directory)
    query_review = review_queries(directory)
    result = json.loads((directory / 'result.json').read_text())
    for filename in ['ruleset.json', 'starter.json']:
        doc = json.loads((directory / filename).read_text())
        expected = doc['metadata'].pop('hash')
        assert hashlib.sha256(json.dumps(doc, sort_keys=True, ensure_ascii=False,
                                        separators=(',', ':')).encode()).hexdigest() == expected
    roster = result['arena_roster']
    views = roster['views']
    decoded = {p.stem: checkpoint(p.read_bytes()) for p in (directory / 'roster-checkpoints').glob('*.match')}
    expected_names = ['empty-lobby', 'after-leave', 'full-lobby', 'pending-before-crash', 'pending-after-crash']
    assert set(decoded) == set(roster['checkpoints']) == set(expected_names + [f'maximum-page-{p}' for p in range(1, 9)])
    assert [v['name'] for v in views] == expected_names + [f'maximum-page-{p}' for p in range(1, 9)]
    seats = dict(zip(['red:1', 'red:2', 'blue:1', 'blue:2'], map(offline_uuid,
                ['SgRelayTarget', 'SgRelaySource', 'SgArenaBlue', 'SgArenaPeer'])))
    states = [(0, 0, False, {}), (0, 3, False, {}), (0, 6, False, {}),
              (1, 12, True, {'red:2': 2}), (1, 12, True, {'red:2': 2})]
    for name, (tick, revision, started, pending) in zip(expected_names, states):
        d = decoded[name]
        assert d['id'] == result['arena_room_id'] and d['host'] == seats['red:1']
        assert d['reference'] == ['genesis:arena_ruleset', '1.1.0', RULE_HASH]
        assert (d['tick'], d['revision'], d['started'], d['pending']) == (tick, revision, started, pending)
        expected_seats = {} if name == 'empty-lobby' else {'red:1': seats['red:1']} if name == 'after-leave' else seats
        assert d['seats'] == expected_seats and d['points'] == {'red': 0, 'blue': 0}
        positions = dict(POSITIONS)
        if tick == 1: positions['red:2'] = [1, 1]
        assert d['positions'] == positions and d['stateHash'] == starter_hash(tick, positions)
    assert decoded['pending-before-crash'] == decoded['pending-after-crash']
    with zipfile.ZipFile(directory / 'checkpoints.zip') as archive:
        maximum = archive.read(str(uuid.UUID(int=10255)) + '.match')
    for page in range(1, 9):
        assert (directory / 'roster-checkpoints' / f'maximum-page-{page}.match').read_bytes() == maximum
    for view in views:
        name, page, text = view['name'], view['page'], view['text']
        d = decoded[name]
        assert roster['checkpoints'][name] == {'sha256': d['file_sha256'], 'room_id': d['id']}
        assert view['utf8_bytes'] == len(text.encode()) <= 4096
        assert not any(term in text for term in ['输出已截断', '动作', '已提交', 'east'])
        slots = sorted(d['positions'])
        phase = '对局中，席位已锁定' if d['started'] else '等待加入'
        header = (f"竞技席位 {page}/{(len(slots) + 7) // 8} | {d['id']} | revision {d['revision']}"
                  f" | {phase} | 已入座 {len(d['seats'])}/{len(slots)} | 房主 {d['host']}")
        rows = [slot + ' | ' + d['seats'].get(slot, '空闲') + (' | 房主' if d['seats'].get(slot) == d['host'] else '')
                for slot in slots[(page - 1) * 8:page * 8]]
        assert text.splitlines() == [header, *rows]
    return {**query_review, 'roster_views': len(views), 'roster_checkpoints': len(decoded),
            'max_roster_bytes': max(v['utf8_bytes'] for v in views), 'actual_player_uuids': seats,
            'pending_recovered_exactly': True, 'private_actions_excluded': True,
            'design_hashes': 2, 'total_checkpoints': query_review['checkpoints'] + len(decoded)}


if __name__ == '__main__':
    assert __debug__, 'Run without Python optimization'
    root = Path(__file__).resolve().parent
    kinds = sys.argv[1:] or ['paper', 'folia']
    results = {}
    for kind in kinds:
        assert kind in ['paper', 'folia']
        results[kind] = review(root / kind)
        (root / kind / 'independent-review.json').write_text(json.dumps(results[kind], indent=2) + '\n')
    if len(kinds) == 2:
        for p in (root / 'paper/roster-checkpoints').glob('*.match'):
            a, b = checkpoint(p.read_bytes()), checkpoint((root / 'folia/roster-checkpoints' / p.name).read_bytes())
            for d in (a, b):
                d.pop('file_sha256'); d.pop('id')
            assert a == b
        with zipfile.ZipFile(root / 'paper/checkpoints.zip') as a, zipfile.ZipFile(root / 'folia/checkpoints.zip') as b:
            assert a.namelist() == b.namelist()
            assert all(a.read(n) == b.read(n) for n in a.namelist())
    print(json.dumps(results, indent=2))
