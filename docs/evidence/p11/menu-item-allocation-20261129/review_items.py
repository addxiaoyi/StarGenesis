"""Independent gzip/NBT item inspection and arithmetic on retained allocation samples."""
import base64
import gzip
import json
from pathlib import Path
import statistics
import struct


class Nbt:
    def __init__(self, raw): self.raw, self.at = raw, 0
    def take(self, count):
        assert count >= 0 and self.at + count <= len(self.raw)
        value = self.raw[self.at:self.at + count]; self.at += count; return value
    def number(self, pattern): return struct.unpack('>' + pattern, self.take(struct.calcsize('>' + pattern)))[0]
    def text(self):
        raw = self.take(self.number('H')).replace(b'\xc0\x80', b'\0')
        return raw.decode('utf-8', 'surrogatepass').encode('utf-16-be', 'surrogatepass').decode('utf-16-be')
    def tag(self, kind):
        if kind in range(1, 7): return self.number({1:'b', 2:'h', 3:'i', 4:'q', 5:'f', 6:'d'}[kind])
        if kind == 8: return self.text()
        if kind == 9:
            subtype, length = self.number('B'), self.number('i'); assert 0 <= length <= 65536
            return [self.tag(subtype) for _ in range(length)]
        if kind == 10:
            value = {}
            while subtype := self.number('B'):
                name = self.text(); assert name not in value; value[name] = self.tag(subtype)
            return value
        if kind in [7, 11, 12]:
            length = self.number('i'); assert 0 <= length <= 65536
            return [self.number({7:'b', 11:'i', 12:'q'}[kind]) for _ in range(length)]
        raise AssertionError('Unknown NBT tag ' + str(kind))


FILTERED = {'BlueprintAssemblyMenu', 'ProgramEditorMenu', 'ProtocolInboxMenu', 'SharedEcologyMenu'}
LORE = [[], [''], ['', 'first', '', 'last', ''], ['坐标 -16, 16, 0', '能力 [SENSE, MOVE]', '点击选择组件 core'],
        ['§a颜色 &b <red> literal', '中文 😀 🧪 é', 'line\nnext\tend', ' '], ['行 ' + str(i) for i in range(256)]]


def audit(directory, materials, menu_inventory):
    directory = Path(directory)
    summary = json.loads((directory / 'comparison-summary.json').read_text())
    assert summary['passed'] and summary['isolation_checks'] == 42
    assert sorted(summary['menus']) == sorted(menu_inventory) and summary['materials'] == materials
    expected_keys = {(menu, material, index) for menu in menu_inventory for material in materials for index in range(6)}
    actual_keys, signatures = set(), []
    with (directory / 'comparisons.jsonl').open() as source:
        for line in source:
            row = json.loads(line); menu, material, index = key = row['menu'], row['material'], row['case']
            assert key in expected_keys and key not in actual_keys and row['equal']; actual_keys.add(key)
            original, current = (base64.b64decode(row[name], validate=True) for name in ['expected', 'actual'])
            assert original == current
            nbt = Nbt(gzip.decompress(current)); assert nbt.number('B') == 10 and nbt.text() == ''
            value = nbt.tag(10); assert nbt.at == len(nbt.raw)
            title = '' if index == 0 else '§b 🧪 <gold> "编辑"' if index == 4 else '菜单 ' + str(index)
            lore = [line for line in LORE[index] if menu not in FILTERED or line != '']
            components = {'minecraft:custom_name': title}
            if lore: components['minecraft:lore'] = lore
            assert value == {'DataVersion': 4671, 'id': 'minecraft:' + material.lower(), 'count': 1, 'components': components}, key
            signatures.append((key, original))
    assert actual_keys == expected_keys and len(actual_keys) == summary['comparisons'] == 5628
    rows = [json.loads(line) for line in (directory / 'measurements.jsonl').read_text().splitlines()]
    scenarios = ['empty-cell', 'program-node', 'blank-filler', 'book-button']
    assert len(rows) == 120
    measurements = {}
    for scenario in scenarios:
        selected = [row for row in rows if row['scenario'] == scenario]
        assert len(selected) == 30
        for pair in range(15):
            items = selected[pair * 2:pair * 2 + 2]
            assert [row['sample'] for row in items] == [pair, pair]
            assert [row['candidate'] for row in items] == ([False, True] if pair % 2 == 0 else [True, False])
        values = {}
        for label, candidate in [('original', False), ('candidate', True)]:
            group = [row for row in selected if row['candidate'] == candidate]
            assert all(row['count'] == 1024 and row['allocated_bytes'] > 0 and row['nanoseconds'] > 0 for row in group)
            values[label] = {metric: statistics.median(row[field] / row['count'] for row in group)
                             for metric, field in [('bytes_per_item', 'allocated_bytes'), ('ns_per_item', 'nanoseconds')]}
        measurements[scenario] = values | {
            'allocation_reduction_percent': 100 * (1 - values['candidate']['bytes_per_item'] / values['original']['bytes_per_item']),
            'time_reduction_percent': 100 * (1 - values['candidate']['ns_per_item'] / values['original']['ns_per_item'])}
    return dict(comparisons=len(actual_keys), isolation_checks=summary['isolation_checks'], measurements=measurements), signatures
