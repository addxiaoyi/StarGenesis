"""Independent signed-package, player-record and clone-provenance decoders.
Imported by review_exports.py; requires Python cryptography, no Java codecs.
Covers the archived fixtures and their private editor/assembly/laboratory checkpoints.
"""
import copy
import json
from pathlib import Path
from cryptography.hazmat.primitives.serialization import load_der_public_key
from review_grid import Reader, sha, grid, state_hash, total

ROOT = Path(__file__).resolve().parent
HASHES = 0


def document(data):
    global HASHES
    doc = json.loads(data)
    unhashed = copy.deepcopy(doc)
    expected = unhashed['metadata'].pop('hash')
    assert sha(json.dumps(unhashed, ensure_ascii=False, sort_keys=True, separators=(',', ':')).encode()) == expected
    HASHES += 1
    return doc


def package(data, publisher):
    r = Reader(data)
    assert (r.integer(), r.number('B'), r.identity()) == (0x53474431, 1, publisher['author'])
    fingerprint = r.take(64).decode('ascii')
    key = r.take(r.number('H'))
    assert fingerprint == publisher['keyFingerprint'] == sha(key)
    encoded = r.take(r.integer())
    doc = document(encoded)
    assert doc['metadata']['author'] == publisher['author']
    statement = f"StarGenesis/DesignSignature/1\n{publisher['author']}\n{fingerprint}\n{sha(encoded)}".encode()
    load_der_public_key(key).verify(r.take(64), statement)
    r.end()
    return doc


def envelope(data, owner, domain):
    assert sha(data[:-32]) == data[-32:].hex()
    r = Reader(data[:-32])
    assert (r.integer(), r.integer(), r.identity(), r.text(True)) == (0x53475053, 1, owner, domain)
    fields = {}
    for _ in range(r.integer()):
        key = r.text(True)
        assert key not in fields
        fields[key] = r.take(r.integer())
    r.end()
    return fields


def editor(fields, owner, domain):
    r = Reader(fields[f'{domain}-editor-checkpoint-v1'])
    if domain == 'program':
        assert (r.integer(), r.integer(), r.identity()) == (0x53475031, 1, owner)
        count, parameter = r.integer(), r.integer()
        assert 0 <= parameter < 24
    else:
        assert (r.integer(), r.text()) == (0x53474531, owner)
        count = r.integer()
    assert 0 <= count <= 32
    saved, draft = document(r.text()), document(r.text())
    preview = r.text() if r.number('?') else None
    history = [document(r.text()) for _ in range(count)]
    r.end()
    persisted = document(fields[f'{domain}-saved-v1'])
    for doc in [saved, draft, persisted] + history:
        assert doc['metadata']['author'] == owner and doc['kind'] == domain.upper()
        assert doc['metadata']['permissions'] == dict(publicRead=False, allowClone=False, editors=[])
    if preview and domain == 'program':
        assert document(preview) == draft
    return dict(saved=saved, draft=draft, persisted=persisted, preview=preview, history=history)


def verify_clone(doc, source, owner, domain):
    m = doc['metadata']
    assert m['id'] == {'value': 'genesis:player/' + owner.replace('-', '')}
    assert m['source'] == f'genesis:{domain}-editor' and m['version'] == '1.0.0'
    assert m['dependencies'] == [dict(id=source['metadata']['id'], version=source['metadata']['version'], hash=source['metadata']['hash'])]
    assert {k: v for k, v in doc.items() if k != 'metadata'} == {k: v for k, v in source.items() if k != 'metadata'}


def laboratory(fields, owner, tick):
    r = Reader(fields['laboratory-checkpoint-v1'])
    assert (r.integer(), r.integer()) == (0x53475250, 1)
    baseline, current = grid(r.take(r.integer()), owner), grid(r.take(r.integer()), owner)
    assert baseline['tick'] == 0 and current['tick'] == tick and r.integer() == tick
    for t in range(tick):
        assert (r.long(), r.integer()) == (t, 1)
        assert (r.identity(), r.long(), r.text(), r.integer()) == (owner, 0, 'wait', 0)
    r.end()
    expected = copy.deepcopy(baseline)
    expected['tick'] = tick
    expected['hash'] = state_hash(expected)
    assert expected == current and total(baseline) == total(current)
    return current['hash']


def assembly(fields, owner, count):
    data = fields['blueprint-assembly-checkpoint-v1']
    assert sha(data[:-32]) == data[-32:].hex()
    r = Reader(data[:-32])
    assert (r.integer(), r.integer(), r.identity()) == (0x53474131, 1, owner)
    doc = document(r.text())
    assert r.integer() == count == len(doc['components'])
    r.end()
    return doc
