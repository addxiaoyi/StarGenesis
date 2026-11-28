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
    assert 1 <= len(value['nodes']) <= 256 and value['maxInstructionsPerStep'] == 64
    nodes = {node['id']: node for node in value['nodes']}
    assert len(nodes) == len(value['nodes'])
    pairs, inputs = set(), {name: [] for name in nodes}
    for edge in value['edges']:
        source, target = edge['from'], edge['to']
        assert source in nodes and target in nodes and (source, target) not in pairs
        pairs.add((source, target))
        assert nodes[source]['outputType'] == nodes[target]['inputType']
        inputs[target].append(source)
    counts = {'SENSE': 0, 'HARVEST': 1, 'CONSTANT': 0, 'SUBTRACT': 2, 'ABS': 1, 'WAIT': 0, 'DIVIDE': 2}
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
