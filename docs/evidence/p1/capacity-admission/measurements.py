from collections import Counter
import re

LINE = re.compile(rb'^P1 default capacity: agents=(\d+) gap=(\d+) order=([0-9:/]+) world=([a-z0-9-]+) seed=(-\d+) ticks=(\d+) reason=([A-Z_]+) checkpoints=(\d+) maximumBytes=(\d+)\r?$', re.MULTILINE)

def read_measurements(path):
    rows = []
    # javac diagnostics may use the host code page; measurement records are strictly ASCII.
    for match in LINE.finditer(path.read_bytes()):
        agents, gap, order, world, seed, ticks, reason, checkpoints, size = (v.decode('ascii') for v in match.groups())
        row = dict(agents=int(agents), gap=int(gap), order=order, world=world, seed=int(seed),
                   ticks=int(ticks), reason=reason, checkpoints=int(checkpoints), maximumBytes=int(size))
        assert 1 <= row['agents'] <= 4 and 1 <= row['gap'] <= 3
        assert re.fullmatch(r'lab-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}', world)
        assert len(seed) == 20 and -(2**63) <= row['seed'] < 0
        assert 1 <= row['ticks'] <= 2400 and row['checkpoints'] == (row['ticks'] + 99) // 100 + 1
        assert 0 < row['maximumBytes'] <= 4 * 1024 * 1024
        assert reason in ('DURATION_COMPLETE', 'ALL_RESOURCES_DELIVERED')
        positions = order.split('/')
        assert len(positions) == row['agents'] and set(positions) == set(('1:1', '1:3', '2:1', '2:3')[:row['agents']])
        rows.append(row)
    assert len(rows) == 99
    assert len({(r['agents'], r['gap'], r['order']) for r in rows}) == 99
    assert Counter((r['agents'], r['gap']) for r in rows) == Counter({(a, g): (1, 2, 6, 24)[a-1] for a in range(1, 5) for g in range(1, 4)})
    return sorted(rows, key=lambda r: (r['agents'], r['gap'], r['order']))
