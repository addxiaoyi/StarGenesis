import hashlib,struct,uuid
import ecology_review as review
sha=lambda raw: hashlib.sha256(raw).hexdigest()
current_key = 'ecosystem-checkpoint-v4'
records = current_states = old_states = intentionally_invalid = 0
number = lambda value, fmt='q': struct.pack('>' + fmt, value)
def text(value):
    raw = value.encode('utf-8'); return number(len(raw), 'i') + raw

def legacy(data):
    """Independently parse and rehash fixed initial v1/v2/v3 fixtures."""
    global old_states
    reader = review.Reader(data)
    assert reader.number('>I') == 0x53474543
    version = reader.number('>i'); assert 1 <= version <= 3
    settings_start = reader.offset
    world, seed = reader.text(64), reader.number('>q')
    assert [reader.number(fmt) for fmt in ['>i', '>q', '>q', '>i', '>i']] == [24, 3000, 128, 8, 6]
    if version >= 2:
        assert reader.number('>i') == 24
    assert reader.number('>i') == 180 and reader.number('>i') == 3
    founders = [([reader.number('>i') for _ in range(4)], reader.number('>q')) for _ in range(3)]
    assert founders == [([3, 1, 48, 4], 1), ([2, 1, 72, 6], 1), ([1, 1, 96, 8], 2)]
    if version == 3:
        assert [reader.number('>i') for _ in range(3)] == [0, 0, 0]
    settings = data[settings_start:reader.offset]
    if version >= 2:
        assert reader.number('>q') == 4
    assert reader.text(32) == 'ecology/' + str(version)
    assert reader.text(64) == world and reader.number('>q') == seed
    assert [reader.number('>q') for _ in range(3)] == [0, 128, 0]
    if version == 3:
        assert reader.number('>i') == 0
    assert [reader.number(fmt) for fmt in ['>i', '>i', '>q', '>i']] == [3, 3, 1, 2000]
    assert [reader.number('>q') for _ in range(5)] == [0, 0, 0, 0, 131]
    if version >= 2:
        assert [reader.number('>q') for _ in range(5)] == [0, 0, 4, 0, 4]
    digest = reader.text(64); organisms_start = reader.offset
    assert reader.number('>i') == 3
    for ident, (genome, energy) in enumerate(founders):
        assert reader.number('>q') == ident and [reader.number('>i') for _ in range(4)] == genome
        assert reader.number('>q') == 0 and reader.number('>q') == energy
    reader.end()
    state = text('ecology/' + str(version)) + settings + number(0) + number(128) + number(0)
    if version == 3:
        state += number(0, 'i')
    if version >= 2:
        state += b''.join(number(n) for n in [4, 0, 0, 0])
    state += b''.join(number(n) for n in [3, 0, 0, 0, 0]) + data[organisms_start:]
    assert sha(state) == digest
    old_states += 1
    return dict(version=version, world_id=world, seed=seed)

def player(data, owner, label):
    global records, current_states, intentionally_invalid
    assert hashlib.sha256(data[:-32]).digest() == data[-32:]
    reader = review.Reader(data[:-32])
    assert (reader.number('>I'), reader.number('>I'), reader.identity()) == (0x53475053, 1, owner)
    utf = lambda: reader.take(reader.number('>H')).decode()
    assert utf() == 'ecology'
    fields, states = {}, {}
    for _ in range(reader.count(4)):
        key = utf(); assert key not in fields and key in [f'ecosystem-checkpoint-v{i}' for i in range(1, 5)]
        fields[key] = reader.take(reader.count(65536))
    reader.end(); records += 1
    ident = uuid.UUID(owner).int
    seed = (ident >> 64) ^ (ident & ((1 << 64) - 1))
    if seed >= 1 << 63: seed -= 1 << 64
    for key, encoded in fields.items():
        if encoded == b'\x00':
            assert label in ['current-priority-input', 'current-priority'] and key != current_key
            intentionally_invalid += 1; continue
        if encoded[:4] != bytes.fromhex('53474543'):
            assert label in ['corrupt-current-input', 'corrupt-current-after'] and key == current_key
            repaired = bytearray(encoded); repaired[0] = 0x53
            review.ecology(bytes(repaired))
            intentionally_invalid += 1; continue
        if struct.unpack('>i', encoded[4:8])[0] == 4:
            value = review.ecology(encoded); current_states += 1
        else:
            value = legacy(encoded)
        assert value['world_id'] == 'eco-' + owner.replace('-', '') and value['seed'] == seed
        states[key] = value
    return fields, states
