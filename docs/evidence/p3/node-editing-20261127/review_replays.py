"""Independent stdlib-only review of the debugger's archived laboratory fixtures.

Run: python3 docs/evidence/p3/node-editing-20261127/review_replays.py
This checks the recorded gather/empty frames, not the general simulation engine.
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


def replay(data, owner, expected_tick):
    assert hashlib.sha256(data[:-32]).digest() == data[-32:]
    r = Reader(data[:-32])
    assert (r.integer(), r.integer(), r.identity(), r.text(True)) == (0x53475053, 1, owner, 'laboratory')
    assert r.integer() == 1
    assert r.text(True) == 'laboratory-checkpoint-v1'
    replay_data = r.take(r.integer())
    r.end()
    r = Reader(replay_data)
    assert (r.integer(), r.integer()) == (0x53475250, 1)
    baseline, current = grid(r.take(r.integer()), owner), grid(r.take(r.integer()), owner)
    assert baseline['tick'] == 0 and current['tick'] == expected_tick
    assert baseline['agent'][3] == 0
    assert r.integer() == expected_tick
    reconstructed = copy.deepcopy(baseline)
    frames = []
    for tick in range(expected_tick):
        assert r.long() == tick
        commands = r.integer()
        assert commands == (1 if tick == 0 else 0)
        if commands:
            assert (r.identity(), r.long(), r.text(), r.integer()) == (owner, 0, 'gather', 0)
            _, x, y, _ = reconstructed['agent']
            cell = reconstructed['cells'][y * reconstructed['width'] + x]
            assert cell == [False, 1]
            cell[1] -= 1
            reconstructed['agent'][3] += 1
        reconstructed['tick'] += 1
        frames.append(dict(tick=tick, actions=['gather'] if commands else []))
    r.end()
    reconstructed['hash'] = state_hash(reconstructed)
    assert reconstructed == current
    assert total(baseline) == total(current)
    return dict(tick=expected_tick, state_hash=current['hash'], total_resources=total(current),
                inventory=current['agent'][3], frames=frames)


def main():
    root = Path(__file__).resolve().parent
    all_bytes = {}
    for kind in ['paper', 'folia']:
        folder = root / kind
        result = json.loads((folder / 'result.json').read_text())
        assert result['kind'] == kind and result['passed'] and result['lifecycle'] == 'completed'
        assert len(result["checks"]) == 35 and all(result['checks'].values())
        assert json.loads((folder / 'ops.json').read_text()) == []
        for name, key in [('server.log', 'server_log_sha256'), ('commands.log', 'command_log_sha256')]:
            assert sha((folder / name).read_bytes()) == result[key]
        assert result['lifecycles'][0]['signal'] == 'SIGKILL'
        assert len(result['lifecycles']) == 3 and result['lifecycles'][1]['signal'] == 'SIGKILL' and result['lifecycles'][2]['exit_code'] == 0
        snapshots, raw = {}, {}
        for name, tick in [('before', 0), ('applied', 1), ('advanced', 2), ('before-crash', 2), ('recovered-applied', 3)]:
            data = (folder / 'checkpoints' / (name + '.state')).read_bytes()
            assert sha(data) == result['checkpoints'][name]
            snapshots[name] = replay(data, result['owners'][0], tick)
            raw[name] = data
        assert raw['advanced'] == raw['before-crash']
        for name, status in [('ready', '已执行 0/2'), ('breakpoint', '断点 harvest'),
                             ('complete', '拟执行动作 1'), ('page-two-breakpoint', '已执行 45/47'),
                             ('arithmetic-error', '执行失败 ARITHMETIC_ERROR'), ('restarted', '快照 tick 2')]:
            assert len(result['views'][name]) == 54
            assert status in result['views'][name][51]
        assert '拟执行动作 0' in result['views']['arithmetic-error'][51]
        assert 'n45' in result['views']['page-two-breakpoint'][0]
        report = dict(consistent=True, checkpoints=5, recomputed_grid_hashes=10,
                      independently_replayed_frames=8, view_transcripts=6, runtime_checks=35,
                      snapshots=snapshots,
                      scope='Recorded single-agent gather and empty-frame fixtures only; no human, physical power-loss or performance acceptance.')
        (folder / 'independent-review.json').write_text(json.dumps(report, indent=2) + '\n')
        all_bytes[kind] = raw
    assert all_bytes['paper'] == all_bytes['folia']
    print(json.dumps(dict(consistent=True, checkpoints=10, recomputed_grid_hashes=20,
                         independently_replayed_frames=16, paper_folia_bytes_equal=True)))


if __name__ == '__main__':
    main()
