"""Independently decode the archived editor records and verify their graph changes.

Run: python3 docs/evidence/p3/node-editing-20261127/review_programs.py
Uses Python stdlib only; does not invoke the Java codec/compiler/interpreter.
"""
import copy
import json
from pathlib import Path

from review_replays import Reader, sha


def program(data, owner):
    value = json.loads(data)
    unhashed = copy.deepcopy(value)
    expected = unhashed['metadata'].pop('hash')
    actual = sha(json.dumps(unhashed, ensure_ascii=False, sort_keys=True, separators=(',', ':')).encode())
    assert actual == expected
    assert value['kind'] == 'PROGRAM'
    assert value['metadata']['author'] == owner and value['metadata']['schemaVersion'] == 1
    assert value['metadata']['permissions'] == {'allowClone': False, 'editors': [], 'publicRead': False}
    assert 1 <= len(value['nodes']) <= 42 and value['maxInstructionsPerStep'] == 64
    nodes = {node['id']: node for node in value['nodes']}
    assert len(nodes) == len(value['nodes'])
    pairs, inputs = set(), {name: [] for name in nodes}
    for edge in value['edges']:
        source, target = edge['from'], edge['to']
        assert source in nodes and target in nodes and (source, target) not in pairs
        pairs.add((source, target))
        assert nodes[source]['outputType'] == nodes[target]['inputType']
        inputs[target].append(source)
    counts = {'SENSE': 0, 'HARVEST': 1, 'CONSTANT': 0, 'SUBTRACT': 2, 'ABS': 1}
    for name, node in nodes.items():
        assert len(inputs[name]) == counts[node['operation']]
    pending, visited = set(nodes), set()
    while pending:
        ready = {name for name in pending if set(inputs[name]) <= visited}
        assert ready, 'cycle'
        visited.update(ready)
        pending.difference_update(ready)
    return value


def read_record(data, owner):
    assert sha(data[:-32]) == data[-32:].hex()
    r = Reader(data[:-32])
    assert (r.integer(), r.integer(), r.identity(), r.text(True), r.integer()) == (0x53475053, 1, owner, 'program', 2)
    fields = {}
    for _ in range(2):
        name = r.text(True)
        assert name not in fields
        fields[name] = r.take(r.integer())
    r.end()
    saved_file = program(fields['program-saved-v1'], owner)
    r = Reader(fields['program-editor-checkpoint-v1'])
    assert (r.integer(), r.integer(), r.identity()) == (0x53475031, 1, owner)
    count, parameter = r.integer(), r.integer()
    assert 0 <= count <= 32 and 0 <= parameter < 24
    saved, draft = program(r.take(r.integer()), owner), program(r.take(r.integer()), owner)
    preview = program(r.take(r.integer()), owner) if r.number('?') else None
    undo = [program(r.take(r.integer()), owner) for _ in range(count)]
    r.end()
    assert saved == saved_file
    for doc in [draft] + undo:
        expected, actual = saved['metadata'].copy(), doc['metadata'].copy()
        expected.pop('hash'); actual.pop('hash')
        assert expected == actual
    if preview:
        assert preview == draft
    return dict(saved=saved, draft=draft, preview=preview, undo=undo,
                hashes_verified=3 + count + (1 if preview else 0))


def node(doc, name):
    return next(n for n in doc['nodes'] if n['id'] == name)


def field(record):
    return node(record['draft'], 'sense_resource')['parameters']['field']


def difference(doc):
    inputs = [edge['from'] for edge in doc['edges'] if edge['to'] == 'node_3']
    assert inputs == ['node_2', 'node_1']
    assert node(doc, 'node_3')['operation'] == 'SUBTRACT'
    assert node(doc, 'node_4')['operation'] == 'ABS'
    assert [e['from'] for e in doc['edges'] if e['to'] == 'node_4'] == ['node_3']
    values = [int(node(doc, name)['parameters']['value']) for name in inputs]
    return values[0] - values[1]


def main():
    root = Path(__file__).resolve().parent
    all_bytes = {}
    for kind in ['paper', 'folia']:
        folder = root / kind
        result = json.loads((folder / 'result.json').read_text())
        assert result['passed'] and result['node_edits'] and len(result['checks']) == 35
        owner = result['owners'][0]
        records, raw = {}, {}
        for name, digest in result['program_checkpoints'].items():
            data = (folder / 'program-checkpoints' / (name + '.state')).read_bytes()
            assert sha(data) == digest
            records[name], raw[name] = read_record(data, owner), data
        assert len(records) == 9
        initial = records['initial']
        assert field(initial) == 'resource_here' and initial['saved'] == initial['draft']
        assert not initial['undo']
        assert field(records['parameters']) == 'inventory'
        assert field(records['retry']) == 'shared_stock'
        assert len(records['parameters']['undo']) == 1 and len(records['retry']['undo']) == 2
        assert records['retry']['undo'][0] == records['parameters']['draft']
        for name in ['parameters', 'retry', 'rewired']:
            assert records[name]['saved'] == initial['saved']
        assert field(records['rewired']) == 'inventory'
        assert difference(records['rewired']['draft']) == -13
        committed = records['committed']
        assert committed['saved'] == committed['draft'] == records['rewired']['draft']
        assert not committed['undo'] and committed['preview'] is None
        assert records['before-edit-crash']['saved'] == committed['saved']
        assert difference(records['before-edit-crash']['draft']) == -24
        assert records['before-edit-crash']['undo'] == [committed['draft']]
        assert raw['before-edit-crash'] == raw['recovered']
        assert records['undone']['draft'] == committed['draft'] and not records['undone']['undo']
        assert raw['committed'] == raw['final']
        views = result['views']['edited-program']
        assert any('node_3' in line and 'IntegerValue[value=-13]' in line for line in views)
        assert any('node_4' in line and 'IntegerValue[value=13]' in line for line in views)
        chats = [json.loads(line) for line in (folder / 'chat-components.ndjson').read_text().splitlines()]
        command = '/genesis program params sense_resource field=resource_here'
        assert any(c['player'] == 'SgDebugOwner' and c['message'].get('click_event') ==
                   {'action': 'suggest_command', 'command': command} for c in chats)
        report = dict(consistent=True, checkpoints=9,
                      independently_verified_design_hashes=sum(r['hashes_verified'] for r in records.values()),
                      rewired_subtraction=-13, downstream_absolute=13, persisted_pending_subtraction=-24,
                      recovered_bytes_equal=True, undo_restores_committed_graph=True, suggestion_event_verified=True,
                      scope='Recorded SENSE/HARVEST/CONSTANT/SUBTRACT/ABS graph fixtures; no human usability acceptance.')
        (folder / 'independent-program-review.json').write_text(json.dumps(report, indent=2) + '\n')
        all_bytes[kind] = raw
    assert all_bytes['paper'] == all_bytes['folia']
    print(json.dumps(dict(consistent=True, editor_checkpoints=18, paper_folia_bytes_equal=True)))


if __name__ == '__main__':
    main()
