"""Independently recompute grid/1 hashes from recorded transcripts, then compare old/new bytes."""
import hashlib
import json
from pathlib import Path
import struct
import sys


class Reader:
    def __init__(self, data):
        self.data, self.offset = data, 0

    def take(self, count):
        assert 0 <= count <= len(self.data) - self.offset
        value = self.data[self.offset:self.offset + count]
        self.offset += count
        return value

    def number(self, format):
        return struct.unpack('>' + format, self.take(struct.calcsize('>' + format)))[0]

    def text(self, short=False):
        return self.take(self.number('H' if short else 'i')).decode('utf-8')


def text(value):
    data = value.encode('utf-8')
    return struct.pack('>i', len(data)) + data


def grid(data):
    reader = Reader(data)
    assert (reader.number('i'), reader.number('i')) == (0x53474743, 1)
    world = reader.text()
    static = reader.take(8 + 4 + 4 + 8 + 4 + 4 + 4 + 8 + 4 + 4)
    width, height = struct.unpack('>ii', static[8:16])
    starts = [reader.take(16 + 4 + 4) for _ in range(reader.number('i'))]
    engine = reader.text()
    tick, stock, state_hash = reader.number('q'), reader.number('q'), reader.text()
    count = reader.number('i')
    assert count == width * height and engine == 'grid/1'
    cells = reader.take(count * 9)
    agents = [reader.take(16 + 4 + 4 + 8) for _ in range(reader.number('i'))]
    assert reader.offset == len(data) and len(agents) == len(starts)
    assert [agent[:16] for agent in agents] == sorted(start[:16] for start in starts)
    payload = text(engine) + text(world) + static + struct.pack('>i', len(starts)) + b''.join(sorted(starts))
    payload += struct.pack('>qq', tick, stock) + cells + struct.pack('>i', len(agents)) + b''.join(agents)
    assert hashlib.sha256(payload).hexdigest() == state_hash
    total = stock
    for offset in range(0, len(cells), 9):
        blocked, units = struct.unpack('>?q', cells[offset:offset + 9])
        assert units >= 0 and (not blocked or units == 0)
        total += units
    for agent in agents:
        x, y, inventory = struct.unpack('>iiq', agent[16:])
        assert 0 <= x < width and 0 <= y < height and inventory >= 0
        assert cells[(y * width + x) * 9] == 0
        total += inventory
    return dict(tick=tick, state_hash=state_hash, resource_total=total, agents=len(agents))


def audit(data):
    reader = Reader(data)
    first = grid(reader.take(reader.number('i')))
    assert first['tick'] == 0
    for tick in range(1, 65):
        assert reader.number('q') == tick
        state_hash = reader.text(True)
        assert reader.number('?') == (tick == 64)
        assert reader.text(True) == ('MAX_STEPS_REACHED' if tick == 64 else '')
        events = reader.number('i')
        assert events == (0 if tick % 8 == 0 else first['agents'])
        for _ in range(events):
            assert reader.text(True)
            assert reader.text(True) in ['action.applied', 'action.rejected']
            fields = {reader.text(True): reader.text(True) for _ in range(reader.number('i'))}
            assert fields.keys() == {'agent', 'action', 'result', 'reason', 'x', 'y'}
        current = grid(reader.take(reader.number('i')))
        assert current['tick'] == tick and current['state_hash'] == state_hash
        assert current['resource_total'] == first['resource_total']
    assert reader.offset == len(data)
    return dict(checkpoints=65, complete_step_results=64, agents=first['agents'],
                resource_total=first['resource_total'], transcript_sha256=hashlib.sha256(data).hexdigest())


def main():
    baseline, *candidates = map(Path, sys.argv[1:])
    assert candidates
    summary = {}
    for size in [1, 16, 64]:
        name = f'grid-{size}.transcript'
        data = (baseline / name).read_bytes()
        summary[name] = audit(data)
        for candidate in candidates:
            assert (candidate / name).read_bytes() == data, f'{candidate}: {name} diverged'
    print(json.dumps(dict(consistent=True, cases=summary, independently_rehashed_checkpoints=195,
                         complete_step_results_compared=192, candidate_count=len(candidates)), indent=2))


if __name__ == '__main__':
    main()
