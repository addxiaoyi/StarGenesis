"""Independent grid decoder and hash calculation for archived clone fixtures.

Imported by review_clones.py; covers recorded single-agent grids only.
"""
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
