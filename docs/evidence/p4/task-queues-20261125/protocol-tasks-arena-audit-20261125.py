import base64,hashlib,hmac,struct,uuid

def offline_uuid(name):
    return str(uuid.UUID(bytes=hashlib.md5(('OfflinePlayer:' + name).encode()).digest(), version=3))

def review_packet(record, room, secret, verb, pending):
    packet = base64.b64decode(record['original_packet'], validate=True)
    assert 64 <= len(packet) <= 8192 and hashlib.sha256(packet).hexdigest() == record['packet_sha256']
    body = packet[:-32]
    assert hmac.compare_digest(hmac.digest(secret, body, 'sha256'), packet[-32:])
    offset = 0
    def take(count):
        nonlocal offset
        value = body[offset:offset + count]
        assert len(value) == count
        offset += count
        return value
    def number(fmt):
        return struct.unpack(fmt, take(struct.calcsize(fmt)))[0]
    def text():
        return take(number('>H')).decode('utf-8')
    assert (number('>i'), number('>i'), number('>B')) == (0x53474143, 3, 0)
    assert [text(), text(), text()] == ['hub_b', 'hub_a', 'runtime_test']
    request, actor = str(uuid.UUID(bytes=take(16))), str(uuid.UUID(bytes=take(16)))
    created, expires = number('>q'), number('>q')
    arguments = [text() for _ in range(number('>B'))]
    assert offset == len(body) and request == record['request_id']
    assert actor == offline_uuid('SgRelayTarget') and expires - created == 30_000
    assert arguments == {'match': ['match', room], 'join': ['join', room, '1', 'red:2'],
                         'leave': ['leave', room, '4']}[verb]
    seen = [int(row['seen']) for row in record['observations']]
    assert len(seen) == 4 and all(a < b for a, b in zip(seen, seen[1:]))
    assert all(row['pending'] == pending for row in record['observations'])
    return {'request_id': request, 'actor_id': actor, 'arguments': arguments,
            'created_at_millis': created, 'expires_at_millis': expires, 'lifetime_millis': 30_000,
            'hmac_verified_locally': True, 'observed_retries': 3, 'held_pending': pending,
            'scope': 'Signature verified against temporary test configuration; secret is not archived.'}
