"""Independent grid hashes and replay of the recorded single-agent wait/gather/empty frames."""
import copy
import hashlib
import json
from pathlib import Path
import struct
import uuid


def sha(data):
    return hashlib.sha256(data).hexdigest()


class Reader:
    def __init__(self, data):
        self.data, self.offset = data, 0

    def take(self, size):
        assert 0 <= size <= len(self.data) - self.offset
        value = self.data[self.offset:self.offset + size]
        self.offset += size
        return value

    def number(self, fmt):
        return struct.unpack('>' + fmt, self.take(struct.calcsize('>' + fmt)))[0]

    def integer(self):
        return self.number('i')

    def long(self):
        return self.number('q')

    def text(self, short=False):
        return self.take(self.number('H') if short else self.integer()).decode('utf-8')

    def identity(self):
        return str(uuid.UUID(bytes=self.take(16)))

    def end(self):
        assert self.offset == len(self.data)


def text(value):
    data = value.encode('utf-8')
    return struct.pack('>i', len(data)) + data


def grid(data, owner):
    r = Reader(data)
    assert (r.integer(), r.integer()) == (0x53474743, 1)
    value = dict(world=r.text(), seed=r.long(), width=r.integer(), height=r.integer(), duration=r.long())
    value['budget'] = [r.integer(), r.integer(), r.integer(), r.long(), r.integer(), r.integer()]
    assert r.integer() == 1
    value['spawn'] = [r.identity(), r.integer(), r.integer()]
    assert value['spawn'][0] == owner
    value.update(engine=r.text(), tick=r.long(), stock=r.long(), hash=r.text())
    assert value['engine'] == 'grid/1'
    assert r.integer() == value['width'] * value['height']
    value['cells'] = [[r.number('?'), r.long()] for _ in range(value['width'] * value['height'])]
    assert r.integer() == 1
    value['agent'] = [r.identity(), r.integer(), r.integer(), r.long()]
    assert value['agent'][0] == owner
    assert all(amount >= 0 for _, amount in value['cells'])
    assert value['stock'] >= 0 and value['agent'][3] >= 0
    r.end()
    assert state_hash(value) == value['hash']
    return value


def state_hash(g):
    payload = text(g['engine']) + text(g['world'])
    payload += struct.pack('>qiiq', g['seed'], g['width'], g['height'], g['duration'])
    payload += struct.pack('>iiiqii', *g['budget'])
    owner, x, y = g['spawn']
    payload += struct.pack('>i', 1) + uuid.UUID(owner).bytes + struct.pack('>ii', x, y)
    payload += struct.pack('>qq', g['tick'], g['stock'])
    payload += b''.join(struct.pack('>?q', *cell) for cell in g['cells'])
    owner, x, y, inventory = g['agent']
    payload += struct.pack('>i', 1) + uuid.UUID(owner).bytes + struct.pack('>iiq', x, y, inventory)
    return sha(payload)


def total(g):
    return g['stock'] + g['agent'][3] + sum(amount for _, amount in g['cells'])


records = frames_verified = grid_hashes = 0

def replay(data, owner, expected_tick=None):
    global records, frames_verified, grid_hashes
    assert hashlib.sha256(data[:-32]).digest() == data[-32:]
    r = Reader(data[:-32])
    assert (r.integer(), r.integer(), r.identity(), r.text(True)) == (0x53475053, 1, owner, 'laboratory')
    assert r.integer() == 1 and r.text(True) == 'laboratory-checkpoint-v1'
    replay_data = r.take(r.integer()); r.end()
    r = Reader(replay_data)
    assert (r.integer(), r.integer()) == (0x53475250, 1)
    baseline, current = grid(r.take(r.integer()), owner), grid(r.take(r.integer()), owner)
    ident = uuid.UUID(owner).int
    seed = (ident >> 64) ^ (ident & ((1 << 64) - 1))
    if seed >= 1 << 63: seed -= 1 << 64
    assert baseline['world'] == 'lab-' + owner.replace('-', '') and baseline['seed'] == seed
    assert baseline['width'] == 16 and baseline['height'] == 8 and baseline['duration'] == 100
    assert baseline['tick'] == 0 and baseline['agent'][3] == 0 and baseline['stock'] == 0
    count = r.integer(); assert 0 <= count <= 72000 and current['tick'] == count
    if expected_tick is not None: assert count == expected_tick
    reconstructed = copy.deepcopy(baseline); frames = []
    for tick in range(count):
        assert r.long() == tick
        command_count = r.integer(); assert 0 <= command_count <= 1
        actions = []
        for _ in range(command_count):
            actor, sequence, action = r.identity(), r.long(), r.text()
            assert actor == owner and sequence == 0 and action in ['wait', 'gather']
            assert r.integer() == 0
            if action == 'gather':
                _, x, y, _ = reconstructed['agent']
                cell = reconstructed['cells'][y * reconstructed['width'] + x]
                assert not cell[0] and cell[1] > 0
                cell[1] -= 1; reconstructed['agent'][3] += 1
            actions.append(action)
        reconstructed['tick'] += 1
        frames.append(dict(tick=tick, actions=actions))
    r.end()
    reconstructed['hash'] = state_hash(reconstructed)
    assert reconstructed == current
    assert total(baseline) == total(current)
    records += 1; frames_verified += count; grid_hashes += 2
    return dict(tick=count, state_hash=current['hash'], total_resources=total(current), inventory=current['agent'][3], frames=frames)
