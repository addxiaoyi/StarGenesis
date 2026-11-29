from pathlib import Path
import hashlib, json, struct

WORK = Path(__file__).resolve().parent
DEST = WORK / 'inputs'
DEST.mkdir()
OWNER = '00000000-0000-0000-0000-000000000001'
cases, expected = [], {}

def file(data):
    name = hashlib.sha256(data).hexdigest() + '.bin'
    path = DEST / name
    if not path.exists(): path.write_bytes(data)
    return name

def utf(value):
    data = value.encode('ascii')
    return struct.pack('>H', len(data)) + data

def signed(body): return body + hashlib.sha256(body).digest()

def body(domain, fields, count=None):
    out = struct.pack('>IIQQ', 0x53475053, 1, 0, 1) + utf(domain) + struct.pack('>i', len(fields) if count is None else count)
    for key, value in fields: out += utf(key) + struct.pack('>i', len(value)) + value
    return out

def enc(name, fields, domain='program', accepted=True, who=OWNER):
    cases.append({'name': name, 'operation': 'encode', 'owner': who, 'domain': domain, 'accepted': accepted,
                  'fields': [{'key': k, 'file': None if v is None else file(v)} for k, v in fields]})
    if accepted:
        encoded = signed(body(domain, sorted(fields)))
        expected[name] = {'sha256': hashlib.sha256(encoded).hexdigest(), 'bytes': len(encoded)}

def dec(name, data, accepted=False, domain='program', who=OWNER, fields=None):
    cases.append({'name': name, 'operation': 'decode', 'owner': who, 'domain': domain, 'accepted': accepted, 'file': file(data)})
    if accepted:
        expected[name] = {'fields': {k: {'bytes': len(v), 'sha256': hashlib.sha256(v).hexdigest()} for k, v in fields}}

sets = [('empty', []), ('single', [('checkpoint', b'\x01')]),
        ('ordered', [('saved', bytes(range(256))), ('draft', b'abc')]),
        ('eight', [(f'k{i}', bytes([i + 1]) * 31) for i in range(8)]),
        ('large', [('draft', bytes(range(256)) * 4096), ('saved', b's' * 262144)]),
        ('at-budget', [(f'k{i}', bytes([i + 1]) * 524202) for i in range(8)])]
for name, fields in sets:
    enc('encode-' + name, fields)
    dec('decode-' + name, signed(body('program', fields)), True, fields=fields)
enc('over-budget', [(f'k{i}', bytes([i + 1]) * (524203 if i == 0 else 524202)) for i in range(8)], accepted=False)
enc('too-many', [(f'k{i}', b'x') for i in range(9)], accepted=False)
enc('zero-field', [('draft', b'')], accepted=False)
enc('oversize-field', [('draft', b'x' * 1048577)], accepted=False)
enc('null-owner', [], who=None, accepted=False)
enc('null-domain', [], domain=None, accepted=False)
enc('null-key', [(None, b'x')], accepted=False)
enc('null-field', [('draft', None)], accepted=False)
for code in range(128):
    char = chr(code)
    for label, key, valid in [('first', char, 97 <= code <= 122),
                              ('rest', 'a' + char, 97 <= code <= 122 or 48 <= code <= 57 or code == 45)]:
        enc(f'name-{label}-{code}', [(key, b'x')], accepted=valid)
        enc(f'domain-{label}-{code}', [], domain=key, accepted=valid)
for name, value, valid in [('empty', '', False), ('max', 'a' + 'b' * 63, True), ('long', 'a' + 'b' * 64, False),
                           ('upper', 'A', False), ('unicode', '界', False), ('astral', 'a🚀', False),
                           ('path', '../data', False), ('slash', 'a/b', False), ('nul', 'a\0b', False)]:
    enc('key-' + name, [(value, b'x')], accepted=valid)
    enc('domain-' + name, [], domain=value, accepted=valid)
base = body('program', [('draft', b'd'), ('saved', b's')])
valid = signed(base)
for n in list(range(60)) + [len(valid) - 33, len(valid) - 32, len(valid) - 1]:
    dec(f'truncate-{n}', valid[:n])
for n in range(len(valid)):
    bad = bytearray(valid); bad[n] ^= 128; dec(f'flip-{n}', bytes(bad))
for name, offset, value in [('magic', 0, 0), ('version', 4, 2), ('count-negative', 33, 0xffffffff), ('count-nine', 33, 9)]:
    bad = bytearray(base); bad[offset:offset + 4] = struct.pack('>I', value); dec(name, signed(bad))
wrong = bytearray(base); wrong[23] = 2; dec('wrong-owner', signed(wrong))
dec('wrong-domain', signed(body('ecology', [('draft', b'x')])))
dec('trailing', signed(base + b'extra'))
dec('duplicate', signed(body('program', [('draft', b'x'), ('draft', b'y')])))
dec('zero-length', signed(body('program', [('draft', b'')])))
dec('invalid-key', signed(body('program', [('invalid/key', b'x')])))
head = body('program', [], 1)
for length in [-1, 0, 2, 32, 33, 1048577, 2147483647]:
    dec('declared-length-' + str(length), signed(head + utf('draft') + struct.pack('>i', length) + b'x'))
dec('invalid-mutf', signed(head + b'\x00\x01\xff' + struct.pack('>i', 1) + b'x'))
dec('record-over-max', b'\0' * 4194305)
# Reader permits the whole record limit, even when the conservative writer budget rejects it.
values = [('a', b'a' * 1048576), ('b', b'b' * 1048576), ('c', b'c' * 1048576)]
remaining = 4194304 - len(signed(body('program', values + [('d', b'')])))
values.append(('d', b'd' * remaining))
maxrecord = signed(body('program', values)); assert len(maxrecord) == 4194304
dec('decode-exact-limit', maxrecord, True, fields=values)
enc('encode-reader-only-limit', values, accepted=False)
# Private decode accepts the empty domain when expected; the public store path still rejects it.
dec('decode-empty-domain', signed(body('', [])), True, domain='', fields=[])
(DEST / 'cases.json').write_text(json.dumps(cases, ensure_ascii=True, indent=2) + '\n')
(DEST / 'oracle.json').write_text(json.dumps(expected, sort_keys=True, indent=2) + '\n')
(WORK / 'input-hashes.json').write_text(json.dumps({p.name: hashlib.sha256(p.read_bytes()).hexdigest() for p in sorted(DEST.iterdir())}, indent=2) + '\n')
(WORK / 'cases-summary.json').write_text(json.dumps({'total': len(cases), 'accepted': sum(c['accepted'] for c in cases),
                                                   'rejected': sum(not c['accepted'] for c in cases)}, indent=2) + '\n')
print((WORK / 'cases-summary.json').read_text())
