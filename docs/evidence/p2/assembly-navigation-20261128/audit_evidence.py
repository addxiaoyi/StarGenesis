"""Portable stdlib audit of assembly navigation observations and saved player state."""
import copy
import hashlib
import io
import json
from pathlib import Path
import struct
import sys
import tarfile
import uuid
import xml.etree.ElementTree as ET

root = Path(sys.argv[1]).resolve()
sha = lambda data: hashlib.sha256(data).hexdigest()
inventory = json.loads((root / 'inventory.json').read_text())
for name, record in inventory['files'].items():
    data = (root / name).read_bytes()
    assert len(data) == record['bytes'] and sha(data) == record['sha256'], name
with tarfile.open(root / 'payload.tar.gz') as archive:
    payload = {member.name: archive.extractfile(member).read() for member in archive.getmembers() if member.isfile()}
assert set(payload) == set(inventory['payload'])
for name, record in inventory['payload'].items():
    assert len(payload[name]) == record['bytes'] and sha(payload[name]) == record['sha256'], name
js = lambda name: json.loads(payload[name])

for label in ['java21', 'java25']:
    build = js(label + '/build.json')
    assert build['plugin_sha256'] == inventory['artifacts'][label]
    with tarfile.open(fileobj=io.BytesIO(payload[label + '/reports.tar.gz'])) as archive:
        reports = [ET.fromstring(archive.extractfile(member).read()) for member in archive.getmembers()
                   if '/TEST-' in member.name and member.name.endswith('.xml')]
    assert len(reports) == build['junit']['suites'] == 124
    for key in ['tests', 'failures', 'errors', 'skipped']:
        assert sum(int(report.get(key, 0)) for report in reports) == build['junit'][key]
    assert build['junit']['tests'] == 1252 and all(build['junit'][key] == 0 for key in ['failures', 'errors', 'skipped'])
    assert 'BUILD SUCCESS' in payload[label + '/verify.log'].decode()
assert all(record['exit_code'] == 0 for record in js('build-commands.json'))
for label in ['python-tests', 'boundaries', 'script-syntax']:
    assert js(label + '-command.json')['exit_code'] == 0
assert 'Ran 32 tests' in payload['python-tests.log'].decode()
assert payload['boundaries.log'].decode().startswith('PASS:')
assert js('baseline-paper-command.json')['exit_code'] == 1
assert "Cannot find module 'mineflayer'" in payload['baseline-paper.log'].decode()

class Reader:
    def __init__(self, data):
        self.data, self.offset = data, 0
    def take(self, length):
        assert 0 <= length <= len(self.data) - self.offset
        value = self.data[self.offset:self.offset + length]
        self.offset += length
        return value
    def number(self, fmt='i'):
        return struct.unpack('>' + fmt, self.take(struct.calcsize(fmt)))[0]
    def text(self, short=False):
        return self.take(self.number('H' if short else 'i')).decode('utf-8')
    def identity(self):
        return str(uuid.UUID(bytes=self.take(16)))
    def end(self):
        assert self.offset == len(self.data)

documents = 0
def document(encoded, owner):
    global documents
    assert 0 < len(encoded) <= 262144
    value = json.loads(encoded)
    unsigned = copy.deepcopy(value)
    digest = unsigned['metadata'].pop('hash')
    assert sha(json.dumps(unsigned, sort_keys=True, separators=(',', ':'), ensure_ascii=False).encode()) == digest
    assert value['kind'] == 'BLUEPRINT' and value['metadata']['author'] == owner
    assert value['metadata']['permissions'] == dict(publicRead=False, allowClone=False, editors=[])
    nodes = {c['id']: c for c in value['components']}
    assert len(nodes) == len(value['components']) and 1 <= len(nodes) <= 32
    assert len({(c['x'], c['y'], c['z']) for c in nodes.values()}) == len(nodes)
    assert all(-16 <= c[key] <= 16 for c in nodes.values() for key in ['x', 'y', 'z'])
    assert all(0 <= c['rotation'] <= 3 for c in nodes.values())
    core = [c['id'] for c in nodes.values() if c['type'] == 'genesis:core']
    assert len(core) == 1
    edges = set()
    neighbors = {key: set() for key in nodes}
    for edge in value['connections']:
        first, second = edge['from'], edge['to']
        assert first in nodes and second in nodes and first != second
        pair = tuple(sorted((first, second)))
        assert pair not in edges
        edges.add(pair)
        neighbors[first].add(second); neighbors[second].add(first)
    order, queue = [], core.copy()
    while queue:
        key = queue.pop(0)
        if key in order:
            continue
        order.append(key); queue.extend(sorted(neighbors[key]))
    assert len(order) == len(nodes)
    documents += 1
    return value, order

records = assemblies = 0
def decode(data, owner, domain):
    global records, assemblies
    assert hashlib.sha256(data[:-32]).digest() == data[-32:]
    reader = Reader(data[:-32])
    assert (reader.number(), reader.number(), reader.identity(), reader.text(True)) == (0x53475053, 1, owner, domain)
    count = reader.number(); assert 1 <= count <= 2
    fields = {}
    for _ in range(count):
        name = reader.text(True); assert name not in fields
        fields[name] = reader.take(reader.number())
    reader.end(); records += 1
    if domain == 'assembly':
        assert set(fields) == {'blueprint-assembly-checkpoint-v1'}
        encoded = fields['blueprint-assembly-checkpoint-v1']
        assert len(encoded) <= 1048576 and hashlib.sha256(encoded[:-32]).digest() == encoded[-32:]
        reader = Reader(encoded[:-32])
        assert (reader.number(), reader.number(), reader.identity()) == (0x53474131, 1, owner)
        blueprint, order = document(reader.take(reader.number()), owner)
        progress = reader.number(); reader.end()
        assert 0 <= progress <= len(order)
        assemblies += 1
        return dict(blueprint=blueprint, progress=progress, order=order)
    assert domain == 'blueprint' and set(fields) == {'blueprint-saved-v1', 'blueprint-editor-checkpoint-v1'}
    saved, _ = document(fields['blueprint-saved-v1'], owner)
    reader = Reader(fields['blueprint-editor-checkpoint-v1'])
    assert (reader.number(), reader.text(), reader.number()) == (0x53474531, owner, 0)
    for _ in range(2):
        assert document(reader.take(reader.number()), owner)[0] == saved
    assert reader.number('?') is False
    reader.end()
    return dict(blueprint=saved)

decoded, raw = {}, {}
for kind in ['baseline-paper', 'paper', 'folia']:
    result = js(kind + '-result.json')
    directory = 'runtime-' + kind
    source = 'baseline-script.mjs' if kind == 'baseline-paper' else 'source/scripts/blueprint_assembly_smoke.mjs'
    expected_jar = inventory['baseline']['java21'] if kind == 'baseline-paper' else inventory['artifacts']['java21']
    assert result['script_sha256'] == sha(payload[source]) and result['plugin_sha256'] == expected_jar
    for name, key in [('server.log', 'server_log_sha256'), ('commands.log', 'command_log_sha256')]:
        assert sha(payload[directory + '/' + name]) == result[key]
    assert js(directory + '/ops.json') == []
    if kind == 'baseline-paper':
        assert not result['passed'] and result['lifecycle'] == 'failed'
        assert result['checks']['navigation_remains_available_when_storage_is_read_only'] is False
        assert len(result['view_actions']) == 6
        for action in result['view_actions'][:5]:
            assert action['before']['sha256'] == action['after']['sha256']
            assert action['before']['inode'] != action['after']['inode']
            assert action['before']['mtime_ns'] != action['after']['mtime_ns']
        action = result['view_actions'][-1]
        assert action['before'] == action['after']
        assert any('无法保存或读取玩家状态' in line for line in action['messages'])
        assert '下层 z=-1' in action['view'][45]
        assert len(result['lifecycles']) == 1 and result['lifecycles'][0]['exit_code'] == 0
    else:
        assert result['passed'] and result['lifecycle'] == 'completed'
        assert len(result['checks']) == 22 and all(result['checks'].values())
        assert len(result['view_actions']) == 82
        for action in result['view_actions']:
            assert action['before'] == action['after'], action['name']
            assert not any('装配步骤未完成' in line for line in action['messages'])
        views = {a['name']: a for a in result['view_actions']}
        assert '下层 z=0' in views['denied-layer-up']['view'][45]
        assert views['denied-close']['view'] is None
        assert '上层 z=-15' in views['lower-bound-16']['view'][46]
        assert '下层 z=15' in views['upper-bound-32']['view'][45]
        assert len(result['mutation_failures']) == 2
        for failure in result['mutation_failures']:
            assert failure['before'] == failure['after'] and failure['view'] == failure['after_view']
        assert '下层 z=0' in result['mutation_failures'][1]['after_view'][45]
        assert '装配进度 1/2' in result['views']['recovered'][49]
        assert '下一组件' in result['views']['recovered'][22]
        assert result['lifecycles'][0]['signal'] == 'SIGKILL' and result['lifecycles'][1]['exit_code'] == 0
        assert js(kind + '-runtime-command.json')['exit_code'] == 0
    decoded[kind], raw[kind] = {}, {}
    for name, checkpoint in result['checkpoints'].items():
        data = payload[directory + '/checkpoints/' + name + '.state']
        assert sha(data) == checkpoint['sha256']
        raw[kind][name] = data
        decoded[kind][name] = decode(data, checkpoint['owner'], checkpoint['domain'])
    assert decoded[kind]['assembly-0']['blueprint'] == decoded[kind]['blueprint-0']['blueprint']
    assert decoded[kind]['assembly-1']['blueprint'] == decoded[kind]['blueprint-1']['blueprint']
    assert decoded[kind]['assembly-0']['progress'] == decoded[kind]['assembly-1']['progress'] == 0
    if kind != 'baseline-paper':
        for name, progress in [('placed-core', 1), ('restarted', 0), ('before-crash', 1), ('recovered', 1), ('completed', 2)]:
            assert decoded[kind][name]['progress'] == progress
            assert decoded[kind][name]['blueprint'] == decoded[kind]['blueprint-0']['blueprint']
        assert raw[kind]['before-crash'] == raw[kind]['recovered'] == raw[kind]['placed-core']
        assert raw[kind]['restarted'] == raw[kind]['assembly-0']
        for name, progress in [('new-blueprint-reset', 0), ('new-blueprint-completed', 2)]:
            assert decoded[kind][name]['progress'] == progress
            assert decoded[kind][name]['blueprint'] == decoded[kind]['blueprint-updated']['blueprint']
        previous = copy.deepcopy(decoded[kind]['blueprint-0']['blueprint'])
        current = copy.deepcopy(decoded[kind]['blueprint-updated']['blueprint'])
        previous['metadata'].pop('hash'); current['metadata'].pop('hash')
        next(c for c in previous['components'] if c['type'] == 'genesis:core')['rotation'] = 1
        assert previous == current
assert raw['paper'] == raw['folia']
assert all(raw['paper'][name] == data for name, data in raw['baseline-paper'].items())
assert js('processes.json')['all_exited']
print(json.dumps(dict(passed=True, payload_files=len(payload), junit_per_jdk=1252, python_tests=32,
                     runtime_checks_per_server=22, unchanged_view_actions_per_server=82,
                     failed_mutations_per_server=2, baseline_unnecessary_replacements=5,
                     player_records=records, assembly_checkpoints=assemblies, verified_design_instances=documents,
                     corresponding_current_player_records=12), indent=2))
