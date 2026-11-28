"""Portable independent audit of editor navigation, commit faults and complete checkpoints."""
import copy
import hashlib
import io
import json
from pathlib import Path
import re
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
    diff = js('jar-diff.json')[label]
    assert not diff['added'] and not diff['removed']
    assert len(diff['changed']) == 7
    assert all(name.startswith(('dev/stargenesis/paper/BlueprintEditorMenu', 'dev/stargenesis/paper/ProgramEditorMenu')) for name in diff['changed'])
    assert sum(diff['nested_instructions_identical'].values()) == 3
    for name, identical in diff['nested_instructions_identical'].items():
        class_name = name[:-6].replace('/', '.')
        texts = [re.sub(r'#\d+', '#', payload[label + '/disassembly/' + version + '-' + class_name + '.txt'].decode())
                 for version in ['baseline', 'current']]
        assert (texts[0] == texts[1]) == identical
assert all(record['exit_code'] == 0 for record in js('build-commands.json'))
for label in ['python-checks', 'boundaries', 'script-syntax', 'script-syntax-final']:
    assert js(label + '-command.json')['exit_code'] == 0
assert 'Ran 32 tests' in payload['python-checks.log'].decode()
assert payload['boundaries.log'].decode().startswith('PASS:')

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

def shape(value):
    data = bytearray()
    def number(n):
        data.extend(struct.pack('>i', n))
    def text(s):
        encoded = s.encode(); number(len(encoded)); data.extend(encoded)
    number(len(value['components']))
    for component in sorted(value['components'], key=lambda c: c['id']):
        text(component['id']); text(component['type'])
        for key in ['x', 'y', 'z', 'rotation']:
            number(component[key])
    edges = sorted('->'.join(sorted((e['from'], e['to']))) for e in value['connections'])
    number(len(edges))
    for edge in edges:
        text(edge)
    return sha(data)

documents = 0
def document(encoded, owner, domain):
    global documents
    if isinstance(encoded, str):
        encoded = encoded.encode()
    assert 0 < len(encoded) <= 262144
    value = json.loads(encoded)
    unsigned = copy.deepcopy(value)
    digest = unsigned['metadata'].pop('hash')
    assert sha(json.dumps(unsigned, sort_keys=True, separators=(',', ':'), ensure_ascii=False).encode()) == digest
    assert value['kind'] == domain.upper() and value['metadata']['author'] == owner
    assert value['metadata']['permissions'] == dict(publicRead=False, allowClone=False, editors=[])
    if domain == 'blueprint':
        nodes = {c['id']: c for c in value['components']}
        assert len(nodes) == len(value['components']) and 1 <= len(nodes) <= 32
        assert len({(c['x'], c['y'], c['z']) for c in nodes.values()}) == len(nodes)
        assert all(-16 <= c[key] <= 16 for c in nodes.values() for key in ['x', 'y', 'z'])
        assert all(0 <= c['rotation'] <= 3 for c in nodes.values())
        assert sum(c['type'] == 'genesis:core' for c in nodes.values()) == 1
        edges = set()
        for edge in value['connections']:
            first, second = edge['from'], edge['to']
            assert first in nodes and second in nodes and first != second
            pair = tuple(sorted((first, second))); assert pair not in edges; edges.add(pair)
    else:
        nodes = {n['id']: n for n in value['nodes']}
        assert len(nodes) == len(value['nodes']) and 1 <= len(nodes) <= 256
        assert 1 <= value['maxInstructionsPerStep'] <= 4096
        assert len(value['edges']) <= 512
        edges = set(); visited = set()
        for edge in value['edges']:
            pair = (edge['from'], edge['to'])
            assert pair[0] in nodes and pair[1] in nodes and pair[0] != pair[1] and pair not in edges
            edges.add(pair)
        while len(visited) < len(nodes):
            ready = {n for n in nodes if n not in visited and all(a in visited for a, b in edges if b == n)}
            assert ready, 'program cycle'; visited.update(ready)
    documents += 1
    return value

records = 0
editors = {'blueprint': 0, 'program': 0}
def decode(data, owner, domain):
    global records
    assert hashlib.sha256(data[:-32]).digest() == data[-32:]
    reader = Reader(data[:-32])
    assert (reader.number(), reader.number(), reader.identity(), reader.text(True)) == (0x53475053, 1, owner, domain)
    assert reader.number() == 2
    fields = {}
    for _ in range(2):
        name = reader.text(True); assert name not in fields
        fields[name] = reader.take(reader.number())
    reader.end(); records += 1
    assert set(fields) == {domain + '-saved-v1', domain + '-editor-checkpoint-v1'}
    saved = document(fields[domain + '-saved-v1'], owner, domain)
    encoded = fields[domain + '-editor-checkpoint-v1']; assert len(encoded) <= 1048576
    reader = Reader(encoded)
    if domain == 'blueprint':
        assert (reader.number(), reader.text()) == (0x53474531, owner)
    else:
        assert (reader.number(), reader.number(), reader.identity()) == (0x53475031, 1, owner)
    undo = reader.number(); assert 0 <= undo <= 32
    parameter = reader.number() if domain == 'program' else None
    assert parameter is None or 0 <= parameter < 24
    checkpoint_saved = document(reader.text(), owner, domain)
    assert checkpoint_saved == saved
    draft = document(reader.text(), owner, domain)
    assert draft['metadata']['id'] == saved['metadata']['id']
    preview = reader.text() if reader.number('?') else None
    if preview is not None:
        if domain == 'blueprint':
            assert preview == shape(draft)
        else:
            assert document(preview, owner, domain) == draft
    history = [document(reader.text(), owner, domain) for _ in range(undo)]
    assert all(d['metadata']['id'] == saved['metadata']['id'] for d in history)
    reader.end(); editors[domain] += 1
    return dict(saved=saved, draft=draft, history=history, preview=preview, parameter=parameter)

def field_count(checkpoint):
    return len(checkpoint['draft']['components' if checkpoint['draft']['kind'] == 'BLUEPRINT' else 'nodes'])

def subtraction(value):
    nodes = {n['id']: n for n in value['nodes']}
    assert nodes['node_1']['operation'] == nodes['node_2']['operation'] == 'CONSTANT'
    assert int(nodes['node_1']['parameters']['value']) == 19
    assert int(nodes['node_2']['parameters']['value']) == 6
    assert nodes['node_3']['operation'] == 'SUBTRACT'
    inputs = [e['from'] for e in value['edges'] if e['to'] == 'node_3']
    assert inputs == ['node_1', 'node_2']
    assert int(nodes[inputs[0]]['parameters']['value']) - int(nodes[inputs[1]]['parameters']['value']) == 13

decoded, raw = {}, {}
for kind in ['baseline-blueprint', 'baseline-program', 'paper', 'folia']:
    baseline = kind.startswith('baseline-')
    result = js(kind + '-result.json'); directory = 'runtime-' + kind
    source = 'baseline-script.mjs' if baseline else 'source/scripts/editor_interactions_smoke.mjs'
    expected_jar = inventory['baseline' if baseline else 'artifacts']['java21']
    assert result['script_sha256'] == sha(payload[source]) and result['plugin_sha256'] == expected_jar
    command = js(kind + '-runtime-command.json')
    assert command['exit_code'] == (1 if baseline else 0)
    assert command['command'][command['command'].index('--plugin-jar') + 1].endswith(('/baseline' if baseline else '') + '/java21/plugin.jar')
    for name, key in [('server.log', 'server_log_sha256'), ('commands.log', 'command_log_sha256')]:
        assert sha(payload[directory + '/' + name]) == result[key]
    assert js(directory + '/ops.json') == []
    assert 'allow-real-settlement: false' in payload[directory + '/plugins/StarGenesis/config.yml'].decode()
    assert 'server-ip=127.0.0.1' in payload[directory + '/server.properties'].decode()
    assert 'real-settlement=disabled' in payload[directory + '/server.log'].decode()
    if baseline:
        assert not result['passed'] and result['lifecycle'] == 'failed'
        assert len(result['checks']) == 1 and not any(result['checks'].values())
        assert len(result['view_actions']) == (4 if kind.endswith('blueprint') else 16)
        for action in result['view_actions']:
            assert action['before']['sha256'] == action['after']['sha256']
            assert action['before']['inode'] != action['after']['inode']
            assert action['before']['mtime_ns'] != action['after']['mtime_ns']
        failure, = result['mutation_failures']
        assert failure['before'] == failure['after'] and failure['view'] != failure['after_view']
        assert any('无法保存或读取玩家状态' in message for message in failure['messages'])
        assert len(result['lifecycles']) == 1 and result['lifecycles'][0]['exit_code'] == 0
    else:
        assert result['passed'] and result['lifecycle'] == 'completed' and result['scenario'] == 'all'
        assert len(result['checks']) == 40 and all(result['checks'].values())
        assert len(result['view_actions']) == 73
        for action in result['view_actions']:
            assert action['before'] == action['after'], action['name']
            assert not any('操作未应用' in line for line in action['messages'])
        views = {a['name']: a for a in result['view_actions']}
        assert '下层 z=0' in views['denied-layer-up']['view'][45]
        assert '模式：移动组件' in views['denied-move-mode']['view'][48]
        assert '[已选择]' in views['denied-move-selection']['view'][22]
        assert '先选择一个蓝图组件。' in views['denied-empty-move-hint']['messages']
        assert 'node_1' in views['select-first']['view'][46] and 'node_2' in views['select-second']['view'][47]
        assert '取消删除选择' in views['denied-removal-on']['view'][49]
        assert '删除节点' in views['denied-removal-off']['view'][49]
        assert any('不匹配' in m for m in views['denied-mismatch']['messages'])
        assert len(result['mutation_failures']) == 14
        for failure in result['mutation_failures']:
            assert failure['before'] == failure['after'] and failure['view'] == failure['after_view']
            assert any('无法保存或读取玩家状态' in line for line in failure['messages'])
            assert not any(any(word in line for word in ['蓝图预览', '编译成功', '蓝图已验证并保存', '行为图已编译验证并保存']) for line in failure['messages'])
        assert any('IntegerValue[value=13]' in slot for slot in result['views']['program-debug-result'])
        assert len(result['lifecycles']) == 2
        assert result['lifecycles'][0]['signal'] == 'SIGKILL' and result['lifecycles'][1]['exit_code'] == 0
    decoded[kind], raw[kind] = {}, {}
    for name, checkpoint in result['checkpoints'].items():
        data = payload[directory + '/checkpoints/' + name + '.state']
        assert sha(data) == checkpoint['sha256']
        raw[kind][name] = data
        decoded[kind][name] = decode(data, checkpoint['owner'], checkpoint['domain'])
    domains = [kind.removeprefix('baseline-')] if baseline else ['blueprint', 'program']
    for domain in domains:
        for index, owner in enumerate(result['owners']):
            initial = decoded[kind][domain + '-initial-' + str(index)]
            assert initial['saved'] == initial['draft'] and not initial['history'] and initial['preview'] is None
            assert field_count(initial) == ((2 if index == 0 else 1) if domain == 'blueprint' else (4 if index == 0 else 2))
            final = payload[directory + '/plugins/StarGenesis/player-state/' + owner + '/' + domain + '.state']
            decode(final, owner, domain)
            expected = domain + ('-saved-after-crash' if not baseline and index == 0 else '-initial-' + str(index))
            assert final == raw[kind][expected]
    if baseline:
        continue
    data = decoded[kind]
    expected_history = {
        'blueprint-placed': 1, 'blueprint-rotated': 2, 'blueprint-moved': 2,
        'blueprint-connected': 2, 'blueprint-disconnected': 3, 'blueprint-removed': 4,
        'blueprint-undone': 3, 'blueprint-preview': 3,
        'program-appended': 1, 'program-deleted': 2, 'program-undone': 1,
        'program-template': 1, 'program-unary': 2, 'program-zero-input': 2, 'program-preview': 1,
    }
    for name, count in expected_history.items():
        assert len(data[name]['history']) == count, name
    assert data['blueprint-removed']['history'][0] == data['blueprint-undone']['draft']
    assert data['program-deleted']['history'][0] == data['program-undone']['draft']
    assert data['program-appended']['history'][0] == data['program-initial-0']['draft']
    for domain in domains:
        assert raw[kind][domain + '-before-crash'] == raw[kind][domain + '-recovered']
        assert raw[kind][domain + '-saved'] == raw[kind][domain + '-saved-after-crash']
        assert data[domain + '-preview']['preview'] is not None
        assert data[domain + '-saved']['saved'] == data[domain + '-preview']['draft']
        assert not data[domain + '-saved']['history'] and data[domain + '-saved']['preview'] is None
    for name in ['placed', 'rotated', 'moved', 'connected', 'disconnected', 'undone', 'preview', 'saved']:
        assert field_count(data['blueprint-' + name]) == 3
    assert field_count(data['blueprint-removed']) == 2
    at_two = lambda name: next(c for c in data['blueprint-' + name]['draft']['components'] if c['x'] == 2)
    assert at_two('placed')['rotation'] == 0 and at_two('rotated')['rotation'] == 1
    assert at_two('moved')['y'] == 1 and at_two('connected')['y'] == 0
    assert len(data['blueprint-connected']['draft']['connections']) == 3
    assert len(data['blueprint-disconnected']['draft']['connections']) == 2
    assert data['blueprint-disconnected']['draft'] == data['blueprint-undone']['draft']
    for name in ['appended', 'undone', 'template', 'preview', 'saved', 'before-crash', 'recovered', 'saved-after-crash']:
        assert field_count(data['program-' + name]) == 5
        subtraction(data['program-' + name]['draft'])
    assert field_count(data['program-deleted']) == 4
    assert data['program-appended']['draft'] == data['program-undone']['draft']
    assert data['program-undone']['parameter'] == 0 and data['program-template']['parameter'] == 1
    for name, op in [('unary', 'NEGATE'), ('zero-input', 'SENSE')]:
        assert field_count(data['program-' + name]) == 6
        assert data['program-' + name]['draft']['nodes'][-1]['operation'] == op
assert raw['paper'] == raw['folia'] and len(raw['paper']) == 27
for kind in ['baseline-blueprint', 'baseline-program']:
    assert all(raw['paper'][name] == value for name, value in raw[kind].items())
assert js('processes.json')['all_exited']
print(json.dumps(dict(passed=True, payload_files=len(payload), junit_per_jdk=1252, python_tests=32,
                     runtime_checks_per_server=40, unchanged_view_actions_per_server=73,
                     failed_mutations_per_server=14, baseline_unnecessary_replacements=20,
                     player_records=records, editor_checkpoints=editors, verified_design_instances=documents,
                     corresponding_current_player_records=27), indent=2))
