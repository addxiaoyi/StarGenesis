"""Portable evidence audit. Uses only Python's standard library; never invokes Java codecs."""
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

ROOT = Path(sys.argv[1]).resolve()
sha = lambda value: hashlib.sha256(value).hexdigest()
COUNTS = dict(documents=0, editors=0, envelopes=0, shape_hashes=0)
inventory = json.loads((ROOT / 'inventory.json').read_text())
for name, expected in inventory['files'].items():
    data = (ROOT / name).read_bytes()
    assert len(data) == expected['bytes'] and sha(data) == expected['sha256'], name
with tarfile.open(ROOT / 'payload.tar.gz') as archive:
    payload = {member.name: archive.extractfile(member).read() for member in archive.getmembers() if member.isfile()}
assert set(payload) == set(inventory['payload'])
for name, expected in inventory['payload'].items():
    assert len(payload[name]) == expected['bytes'] and sha(payload[name]) == expected['sha256'], name


def get(name):
    return payload[name]


def js(name):
    return json.loads(get(name))


class Reader:
    def __init__(self, data):
        self.data, self.offset = data, 0
    def take(self, size):
        assert size >= 0 and self.offset + size <= len(self.data)
        result = self.data[self.offset:self.offset + size]
        self.offset += size
        return result
    def number(self, fmt='i'):
        return struct.unpack('>' + fmt, self.take(struct.calcsize('>' + fmt)))[0]
    def text(self, short=False):
        return self.take(self.number('H' if short else 'i')).decode('utf-8')
    def identity(self):
        return str(uuid.UUID(bytes=self.take(16)))
    def end(self):
        assert self.offset == len(self.data)


def document(raw):
    encoded = raw.encode('utf-8') if isinstance(raw, str) else raw
    assert len(encoded) <= 262144
    doc = json.loads(encoded)
    unsigned = copy.deepcopy(doc)
    expected = unsigned['metadata'].pop('hash')
    assert sha(json.dumps(unsigned, sort_keys=True, ensure_ascii=False, separators=(',', ':')).encode()) == expected
    COUNTS['documents'] += 1
    return doc


def shape(doc):
    parts = []
    def number(value):
        parts.append(struct.pack('>i', value))
    def text(value):
        value = value.encode('utf-8'); number(len(value)); parts.append(value)
    number(len(doc['components']))
    for component in sorted(doc['components'], key=lambda value: value['id']):
        text(component['id']); text(component['type'])
        for key in ['x', 'y', 'z', 'rotation']:
            number(component[key])
    edges = sorted({'->'.join(sorted([value['from'], value['to']])) for value in doc['connections']})
    number(len(edges))
    for edge in edges:
        text(edge)
    COUNTS['shape_hashes'] += 1
    return sha(b''.join(parts))


def editor(raw):
    assert len(raw) <= 1048576
    reader = Reader(raw); magic = reader.number()
    if magic == 0x53474531:
        owner, count, kind = reader.text(), reader.number(), 'BLUEPRINT'
    else:
        assert magic in [0x53475031, 0x53474131] and reader.number() == 1
        owner, count = reader.identity(), reader.number()
        kind = 'PROGRAM' if magic == 0x53475031 else 'ARENA_RULESET'
        if kind == 'PROGRAM':
            assert 0 <= reader.number() < 24
    assert 0 <= count <= 32
    saved, draft = document(reader.text()), document(reader.text())
    flag = reader.number('B'); assert flag in [0, 1]
    preview = reader.text() if flag else None
    history = [document(reader.text()) for _ in range(count)]
    reader.end()
    for value in [saved, draft] + history:
        assert value['kind'] == kind
        assert value['metadata']['author'] == saved['metadata']['author'] == owner
        assert value['metadata']['id'] == saved['metadata']['id']
    if preview:
        if kind == 'BLUEPRINT':
            assert shape(draft) == preview
        else:
            assert document(preview) == draft
    COUNTS['editors'] += 1
    return dict(owner=owner, saved=saved, draft=draft, preview=preview, history=history)


def envelope(raw, expected_owner, domain):
    assert sha(raw[:-32]) == raw[-32:].hex()
    reader = Reader(raw[:-32])
    assert (reader.number(), reader.number(), reader.identity(), reader.text(True)) == (0x53475053, 1, expected_owner, domain)
    fields = {}
    count = reader.number(); assert 1 <= count <= 8
    for _ in range(count):
        name = reader.text(True)
        assert name not in fields
        fields[name] = reader.take(reader.number())
    reader.end()
    saved_key = 'arena-ruleset-saved-v1' if domain == 'arena' else 'blueprint-saved-v1'
    assert set(fields) == {domain + '-editor-checkpoint-v1', saved_key}
    result = editor(fields[domain + '-editor-checkpoint-v1'])
    assert result['owner'] == expected_owner
    persisted = document(fields[saved_key]); assert persisted == result['saved']
    COUNTS['envelopes'] += 1
    return result


# Independent wire and document validation, including old and new output artifacts.
assert 'Ran 32 tests' in get('python-tests.log').decode() and get('python-tests.log').decode().rstrip().endswith('OK')
assert get('boundaries.log').decode().startswith('PASS:')
assert 'Tests run: 38, Failures: 0, Errors: 0, Skipped: 0' in get('focused-final.log').decode()
before = ET.fromstring(get('regression-corrected-before.xml'))
assert tuple(int(before.get(key)) for key in ['tests', 'failures', 'errors']) == (6, 2, 2)
assert len(js('nested-classes.json')) == 4 and all(row['instructions_identical'] for row in js('nested-classes.json'))
for name, raw in payload.items():
    if name.endswith('.editor'):
        editor(raw)
for label in ['java21', 'java25']:
    build = js(label + '/build.json')
    reports = []
    with tarfile.open(fileobj=io.BytesIO(get(label + '/reports.tar.gz'))) as archive:
        for member in archive.getmembers():
            if '/TEST-' in member.name and member.name.endswith('.xml'):
                reports.append(ET.fromstring(archive.extractfile(member).read()))
    assert len(reports) == build['junit']['suites'] == 123
    for key in ['tests', 'failures', 'errors', 'skipped']:
        assert sum(int(report.get(key, 0)) for report in reports) == build['junit'][key]
    assert build['junit']['tests'] == 1247
    assert all(build['junit'][key] == 0 for key in ['failures', 'errors', 'skipped'])
    log = get(label + '-node.log').decode()
    for text in ['# tests 85', '# pass 85', '# fail 0']:
        assert text in log
    old, new = js('probe-results/' + label + '-baseline/findings.json'), js('probe-results/' + label + '-current/findings.json')
    assert old['arena-noop-preserved'] is False and new['arena-noop-preserved'] is True
    for kind in ['arena', 'blueprint']:
        assert 'exceeds its byte budget' in old['large-' + kind]
        assert new['large-' + kind] == old['small-' + kind] == new['small-' + kind] == 'passed'
    names = [name for name in payload if name.startswith('program-reference/' + label + '/')]
    assert len(names) == 39
    for name in names:
        assert get(name) == get(name.replace('program-reference/', 'program-parity/'))

small = [name.split('/')[-1] for name in payload if name.startswith('probe-results/java21-baseline/small-')]
assert len(small) == 10
for name in small:
    assert len({get('probe-results/' + label + '-' + variant + '/' + name)
                for label in ['java21', 'java25'] for variant in ['baseline', 'current']}) == 1
for name in payload:
    if name.startswith('probe-results/java21-current/'):
        assert get(name) == get(name.replace('java21-current/', 'java25-current/'))

runtime = {}
for kind in ['paper', 'folia']:
    result = js(kind + '-result-final.json')
    assert result['passed'] and result['lifecycle'] == 'completed'
    assert len(result['checks']) == 18 and all(result['checks'].values())
    assert result['plugin_sha256'] == js('java21/build.json')['plugin_sha256']
    assert result['fixture_jar_sha256'] == inventory['baseline']['java21']
    assert result['script_sha256'] == sha(get('source/scripts/editor_checkpoints_smoke.mjs'))
    assert result['fixture_source_sha256'] == sha(get('source/scripts/fixtures/EditorCheckpointProbe.java'))
    assert result['lifecycles'][0]['signal'] == 'SIGKILL' and result['lifecycles'][1]['exit_code'] == 0
    assert all(command['exit_code'] == 0 for command in result['fixture_processes'])
    for label in ['server', 'command']:
        path = 'server.log' if label == 'server' else 'commands.log'
        assert sha(get(f'runtime-{kind}-final/{path}')) == result[label + '_log_sha256']
    states = {}
    for name, description in result['checkpoints'].items():
        raw = get(f'runtime-{kind}-final/checkpoints/{name}.state')
        assert sha(raw) == description['sha256']
        states[name] = envelope(raw, description['owner'], description['domain'])
    for domain in ['blueprint', 'arena']:
        full = states[domain + '-full-history']
        assert 20 < len(full['history']) < 32
        assert states[domain + '-saved-after-failure']['saved'] == full['draft']
        pending, recovered = states[domain + '-before-crash'], states[domain + '-recovered']
        assert pending == recovered and pending['preview']
        assert states[domain + '-final']['saved'] == pending['history'][0]
        for index, entry in enumerate(full['history'], start=1):
            if domain == 'blueprint':
                assert entry['components'][0]['rotation'] == (full['draft']['components'][0]['rotation'] - index) % 4
            else:
                assert int(entry['metadata']['version'].split('.')[2]) == int(full['draft']['metadata']['version'].split('.')[2]) - index
    assert len(states['arena-preview']['history']) == len(states['arena-full-history']['history']) - 1
    runtime[kind] = states
assert runtime['paper'] == runtime['folia']
for name in runtime['paper']:
    assert get(f'runtime-paper-final/checkpoints/{name}.state') == get(f'runtime-folia-final/checkpoints/{name}.state')

# Preserve the initial fixture failure without counting it as a successful runtime.
failed = js('paper-result.json')
assert not failed['passed'] and 'Timeout arena' in failed['error'] and failed['lifecycles'][0]['exit_code'] == 0
assert js('processes.json')['all_exited']
print(json.dumps(dict(passed=True, archived_files=len(inventory['files']), payload_files=len(payload),
                     junit_per_jdk=1247, node_per_jdk=85, runtime_checks_per_server=18,
                     unchanged_small_outputs=10, unchanged_program_outputs=78, **COUNTS), indent=2))
