"""Independent blueprint/arena editor wire decoding and shape hashing; no production codecs."""
import copy,hashlib,json,struct,uuid
sha=lambda raw:hashlib.sha256(raw).hexdigest()
COUNTS=dict(documents=0,editors=0,envelopes=0,shape_hashes=0)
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


def decode(fields, owner, domain):
    value=editor(fields[domain+'-editor-checkpoint-v1'])
    assert value['owner']==owner
    saved='arena-ruleset-saved-v1' if domain=='arena' else 'blueprint-saved-v1'
    value['persisted']=document(fields[saved]) if saved in fields else None
    if value['persisted'] is not None:
        assert value['persisted']['metadata']['author']==owner
        assert value['persisted']['kind']==('ARENA_RULESET' if domain=='arena' else 'BLUEPRINT')
    return value
