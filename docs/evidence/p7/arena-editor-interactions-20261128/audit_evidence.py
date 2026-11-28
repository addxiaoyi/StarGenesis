"""Portable independent audit of arena no-op controls, saved review retries and complete checkpoints."""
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
    assert len(diff['changed']) == 4
    assert all(name.startswith('dev/stargenesis/paper/ArenaRulesetMenu') for name in diff['changed'])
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

documents = 0
def document(encoded, owner=None):
    global documents
    if isinstance(encoded, str):
        encoded = encoded.encode()
    assert 0 < len(encoded) <= 262144
    value = json.loads(encoded)
    unsigned = copy.deepcopy(value)
    digest = unsigned['metadata'].pop('hash')
    assert sha(json.dumps(unsigned, sort_keys=True, separators=(',', ':'), ensure_ascii=False).encode()) == digest
    assert value['kind'] == 'ARENA_RULESET'
    if owner:
        assert value['metadata']['author'] == owner
        assert value['metadata']['permissions'] == dict(publicRead=False, allowClone=False, editors=[])
    assert 4 <= value['width'] <= 128 and 4 <= value['height'] <= 128
    assert 1 <= value['durationSteps'] <= 72000 and 1 <= value['unitBudget'] <= 64
    assert value['width'] * value['height'] * value['durationSteps'] * value['unitBudget'] <= 16777216
    if value['metadata']['schemaVersion'] == 2:
        layout = value['layout']; teams = layout['teams']
        assert 2 <= len(teams) <= 8 and len({t['id'] for t in teams}) == len(teams)
        assert all(1 <= len(t['spawns']) <= 16 for t in teams)
        assert sum(len(t['spawns']) for t in teams) <= value['unitBudget']
        assert len(layout['obstacles']) <= 512 and 1 <= len(layout['objectives']) <= 16
        cell = lambda c: (c['x'], c['y'])
        obstacles = {cell(c) for c in layout['obstacles']}
        objectives = {cell(c) for c in layout['objectives']}
        spawns = [cell(c) for team in teams for c in team['spawns']]
        assert len(obstacles) == len(layout['obstacles']) and len(objectives) == len(layout['objectives'])
        assert len(set(spawns)) == len(spawns)
        assert not (obstacles & objectives or obstacles & set(spawns) or objectives & set(spawns))
        assert all(0 <= x < value['width'] and 0 <= y < value['height'] for x, y in obstacles | objectives | set(spawns))
        visited, queue = set(), [spawns[0]]
        while queue:
            point = queue.pop()
            if point in visited:
                continue
            visited.add(point)
            x, y = point
            queue.extend((a, b) for a, b in [(x-1,y),(x+1,y),(x,y-1),(x,y+1)]
                         if 0 <= a < value['width'] and 0 <= b < value['height'] and (a,b) not in obstacles and (a,b) not in visited)
        assert objectives | set(spawns) <= visited
        assert value['victory']['combination'] in ['ANY', 'ALL'] and value['victory']['conditions']
    documents += 1
    return value

records = 0
def decode(data, owner):
    global records
    assert hashlib.sha256(data[:-32]).digest() == data[-32:]
    reader = Reader(data[:-32])
    assert (reader.number(), reader.number(), reader.identity(), reader.text(True)) == (0x53475053, 1, owner, 'arena')
    assert reader.number() == 2
    fields = {}
    for _ in range(2):
        name = reader.text(True); assert name not in fields
        fields[name] = reader.take(reader.number())
    reader.end(); records += 1
    assert set(fields) == {'arena-ruleset-saved-v1', 'arena-editor-checkpoint-v1'}
    saved = document(fields['arena-ruleset-saved-v1'], owner)
    encoded = fields['arena-editor-checkpoint-v1']; assert len(encoded) <= 1048576
    reader = Reader(encoded)
    assert (reader.number(), reader.number(), reader.identity()) == (0x53474131, 1, owner)
    undo = reader.number(); assert 0 <= undo <= 32
    assert document(reader.text(), owner) == saved
    draft = document(reader.text(), owner)
    assert draft['metadata']['id'] == saved['metadata']['id']
    preview = reader.text() if reader.number('?') else None
    if preview is not None:
        assert document(preview, owner) == draft
    history = [document(reader.text(), owner) for _ in range(undo)]
    assert all(d['metadata']['id'] == saved['metadata']['id'] for d in history)
    reader.end()
    return dict(saved=saved, draft=draft, history=history, preview=preview)

submissions = 0
def submission(data, owner):
    global submissions
    assert hashlib.sha256(data[:-32]).digest() == data[-32:]
    reader = Reader(data[:-32])
    assert (reader.number(), reader.number(), reader.identity(), reader.text(True)) == (0x53475231, 3, owner, '')
    millis = reader.number('q'); assert millis > 0
    value = document(reader.text(), owner); reader.end(); submissions += 1
    return value

decoded, raw, candidates = {}, {}, {}
for kind in ['baseline-view', 'baseline-submit', 'paper', 'folia']:
    baseline = kind.startswith('baseline-')
    result = js(kind + '-result.json'); directory = 'runtime-' + kind
    source = 'baseline-script.mjs' if baseline else 'source/scripts/arena_editor_interactions_smoke.mjs'
    assert result['script_sha256'] == sha(payload[source])
    assert result['plugin_sha256'] == inventory['baseline' if baseline else 'artifacts']['java21']
    assert js(kind + '-runtime-command.json')['exit_code'] == (1 if baseline else 0)
    for name, key in [('server.log', 'server_log_sha256'), ('commands.log', 'command_log_sha256')]:
        assert sha(payload[directory + '/' + name]) == result[key]
    assert js(directory + '/ops.json') == []
    assert 'allow-real-settlement: false' in payload[directory + '/plugins/StarGenesis/config.yml'].decode()
    assert 'server-ip=127.0.0.1' in payload[directory + '/server.properties'].decode()
    assert 'real-settlement=disabled' in payload[directory + '/server.log'].decode()
    if baseline:
        assert not result['passed'] and result['lifecycle'] == 'failed'
        assert len(result['lifecycles']) == 1 and result['lifecycles'][0]['exit_code'] == 0
        if kind == 'baseline-view':
            assert result['checks'] == {'non_editing_clicks_do_not_write_or_fail': False}
            assert len(result['view_actions']) == 6
            for action in result['view_actions'][:5]:
                assert action['before']['sha256'] == action['after']['sha256']
                assert action['before']['inode'] != action['after']['inode']
                assert action['before']['mtime_ns'] != action['after']['mtime_ns']
            action = result['view_actions'][-1]
            assert action['before'] == action['after']
            assert any('操作未应用' in message for message in action['messages'])
        else:
            assert result['checks']['saved-before-review-retry_commits_local_save_only']
            assert not result['checks']['saved_review_can_retry_without_repreview']
            assert 'Preview the current arena ruleset before saving' in payload[directory + '/commands.log'].decode()
    else:
        assert result['passed'] and result['lifecycle'] == 'completed' and result['scenario'] == 'all'
        assert len(result['checks']) == 31 and all(result['checks'].values())
        assert len(result['view_actions']) == 44
        for action in result['view_actions']:
            assert action['before'] == action['after'], action['name']
            assert not any('操作未应用' in line for line in action['messages'])
        views = {a['name']: a for a in result['view_actions']}
        assert 'X 0 / 15 | Y 0 / 15' in views['denied-north-8']['view'][4]
        assert '边界外' in views['denied-outside-cell']['view'][10]
        assert views['denied-close']['view'] is None
        assert '元素 目标' in views['denied-next-tool']['view'][4]
        assert '元素 障碍' in views['denied-previous-tool']['view'][4]
        assert '保存并提交审核' in views['rule-info']['view'][23]
        assert len(result['mutation_failures']) == 7
        for failure in result['mutation_failures']:
            assert failure['before'] == failure['after'] and failure['view'] == failure['after_view']
            assert any('无法保存或读取玩家状态' in line for line in failure['messages'])
            assert not any(any(word in line for word in ['规则预览', '竞技规则集已保存', '规则集已提交审核']) for line in failure['messages'])
        assert len(result['submission_failures']) == 2
        for failure in result['submission_failures']:
            assert failure['before']['sha256'] != failure['after']['sha256']
            assert failure['queue_before'] == failure['queue_after']
            assert any('规则集已保存，但提交审核失败' in line for line in failure['messages'])
            assert not any('竞技规则集操作未应用' in line for line in failure['messages'])
        assert len(result['review_gates']) == 2
        for gate in result['review_gates']:
            assert gate['before'] == gate['after']
            assert not any('规则集已提交审核' in line for line in gate['messages'])
        assert 'Preview the current arena ruleset before saving' in '\n'.join(result['review_gates'][0]['messages'])
        gate = result['review_gates'][1]
        assert gate['queue_before'] == gate['queue_after']
        assert any('竞技规则集操作未应用' in line for line in gate['messages'])
        assert len(result['lifecycles']) == 2
        assert result['lifecycles'][0]['signal'] == 'SIGKILL' and result['lifecycles'][1]['exit_code'] == 0
    decoded[kind], raw[kind], candidates[kind] = {}, {}, {}
    for name, checkpoint in result['checkpoints'].items():
        data = payload[directory + '/checkpoints/' + name + '.state']
        assert sha(data) == checkpoint['sha256'] and checkpoint['domain'] == 'arena'
        raw[kind][name] = data
        decoded[kind][name] = decode(data, checkpoint['owner'])
    data = decoded[kind]
    for index, owner in enumerate(result['owners']):
        initial = data['initial-' + str(index)]
        assert initial['saved'] == initial['draft'] and not initial['history'] and initial['preview'] is None
        assert initial['saved']['width'] == initial['saved']['height'] == 16
        assert initial['saved']['metadata']['version'] == '1.0.0'
        final = payload[directory + '/plugins/StarGenesis/player-state/' + owner + '/arena.state']
        decode(final, owner)
        expected = 'initial-' + str(index)
        if index == 0 and kind == 'baseline-submit': expected = 'saved-before-review-retry'
        if index == 0 and not baseline: expected = 'final'
        assert final == raw[kind][expected]
    published = [name for name in payload if name.startswith(directory + '/plugins/StarGenesis/published-designs/')]
    assert len(published) == 2
    for name in published:
        published_document = document(payload[name])
        assert published_document['metadata']['author'] == '00000000-0000-0000-0000-000000000001'
        assert published_document['metadata']['id']['value'] == 'genesis:arena_ruleset'
    review_names = [name for name in payload if name.startswith(directory + '/plugins/StarGenesis/arena-reviews/')]
    assert len(review_names) == (0 if baseline else 3)
    assert all('/pending/' in name and name.endswith('.submission') for name in review_names)
    if kind == 'baseline-submit':
        saved = data['saved-before-review-retry']
        assert saved['saved'] == saved['draft'] and saved['preview'] is None and not saved['history']
        assert saved['saved']['metadata']['version'] == '1.0.1'
    if baseline:
        continue
    for name, history in [('width-edited', 1), ('preview-before-noops', 1), ('map-edited', 2),
                          ('spawn-moved', 2), ('before-review-fault', 1), ('unpreviewed-draft', 1)]:
        assert len(data[name]['history']) == history, name
    assert data['width-edited']['draft']['width'] == 17
    assert data['preview-before-noops']['preview'] is not None
    assert dict(x=6, y=7) in data['map-edited']['draft']['layout']['obstacles']
    moved = data['spawn-moved']['draft']
    assert moved['layout']['teams'][0]['spawns'][0] == dict(x=1, y=0)
    assert moved == data['view-saved']['saved']
    for name, version in [('saved-before-review-retry', '1.0.1'), ('second-review-submitted', '1.0.2'), ('saved-before-crash', '1.0.3')]:
        checkpoint = data[name]
        assert checkpoint['draft'] == checkpoint['saved'] and checkpoint['preview'] is None and not checkpoint['history']
        assert checkpoint['saved']['metadata']['version'] == version
    assert data['unpreviewed-draft']['draft']['metadata']['version'] == '1.0.2'
    assert data['unpreviewed-draft']['saved'] == data['saved-before-review-retry']['saved']
    assert raw[kind]['saved-before-review-retry'] == raw[kind]['review-submitted']
    assert raw[kind]['saved-before-crash'] == raw[kind]['before-crash'] == raw[kind]['recovered'] == raw[kind]['final']
    expected_candidates = {data[name]['saved']['metadata']['hash']: data[name]['saved'] for name in
                           ['saved-before-review-retry', 'second-review-submitted', 'saved-before-crash']}
    for name in review_names:
        encoded = payload[name]; filename = name.rsplit('/', 1)[1]
        candidate = submission(encoded, result['owners'][0]); digest = candidate['metadata']['hash']
        assert filename == digest + '.submission' and candidate == expected_candidates[digest]
        assert payload[directory + '/checkpoints/' + filename] == encoded
        assert result['queue_snapshots']['final'][filename]['sha256'] == sha(encoded)
        candidates[kind][digest] = candidate
    first = result['queue_snapshots']['first']; assert len(first) == 1
    assert all(result['queue_snapshots']['final'][name] == observation for name, observation in first.items())
assert raw['paper'] == raw['folia'] and len(raw['paper']) == 16
assert candidates['paper'] == candidates['folia'] and len(candidates['paper']) == 3
for kind in ['baseline-view', 'baseline-submit']:
    assert all(raw['paper'][name] == raw[kind][name] for name in ['initial-0', 'initial-1'])
assert js('processes.json')['all_exited']
print(json.dumps(dict(passed=True, payload_files=len(payload), junit_per_jdk=1252, python_tests=32,
                     runtime_checks_per_server=31, unchanged_view_actions_per_server=44,
                     failed_player_mutations_per_server=7, partial_submission_failures_per_server=2,
                     baseline_unnecessary_replacements=5, player_records=records,
                     verified_design_instances=documents, pending_submissions=submissions,
                     corresponding_current_player_records=16), indent=2))
