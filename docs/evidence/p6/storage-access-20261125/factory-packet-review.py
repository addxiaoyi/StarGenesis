import base64,hashlib,hmac,struct,uuid

def offline_uuid(name):
    return str(uuid.UUID(bytes=hashlib.md5(('OfflinePlayer:' + name).encode()).digest(), version=3))

class Reader:
    def __init__(self, body):
        self.body, self.offset = body, 0

    def take(self, length):
        assert 0 <= length <= len(self.body) - self.offset
        value = self.body[self.offset:self.offset + length]
        self.offset += length
        return value

    def number(self, fmt):
        return struct.unpack(fmt, self.take(struct.calcsize(fmt)))[0]

    def text(self, fmt, maximum):
        length = self.number(fmt)
        assert 0 <= length <= maximum
        return self.take(length).decode('utf-8')

    def identity(self):
        return str(uuid.UUID(bytes=self.take(16)))

    def end(self):
        assert self.offset == len(self.body)

def receipt_review(encoded, request, digest):
    assert 44 <= len(encoded) <= 18 * 1024 * 1024
    assert hashlib.sha256(encoded[:-32]).digest() == encoded[-32:]
    reader = Reader(encoded[:-32])
    assert (reader.number('>I'), reader.number('>I')) == (0x53474649, 1)
    count = reader.number('>i')
    assert 1 <= count <= 4096
    records = {}
    for _ in range(count):
        identity = reader.identity()
        assert identity not in records
        record = {'digest': reader.take(32).hex(), 'state': reader.number('>B'),
                  'response': reader.text('>i', 4096)}
        assert record['state'] == 1 and record['response']
        records[identity] = record
    reader.end()
    result = records[request]
    assert result['digest'] == digest and '生产任务已排入' in result['response']
    return {'records': count, 'all_done': True, 'request_id': request, **result,
            'checkpoint_sha256': hashlib.sha256(encoded).hexdigest()}

def review_packet(record, secret, receipt_bytes):
    packet = base64.b64decode(record['packet_base64'], validate=True)
    assert 64 <= len(packet) <= 8192 and hashlib.sha256(packet).hexdigest() == record['packet_sha256']
    body = packet[:-32]
    assert hmac.compare_digest(hmac.digest(secret, body, 'sha256'), packet[-32:])
    reader = Reader(body)
    assert (reader.number('>I'), reader.number('>I'), reader.number('>B')) == (0x53474643, 1, 0)
    source, target = reader.text('>H', 32), reader.text('>H', 32)
    assert (source, target) == ('hub_a', 'hub_b')
    request, actor = reader.identity(), reader.identity()
    count = reader.number('>B')
    assert 1 <= count <= 8
    arguments = [reader.text('>H', 512) for _ in range(count)]
    reader.end()
    assert actor == offline_uuid('SgRelaySource') == record['actor_id']
    assert record['other_actor_id'] == offline_uuid('SgRelayTarget')
    assert request == record['request_id']
    assert arguments == ['station', 'queue', 'factory:frame', '1', '1']
    assert int(record['next_retry_seen_nanos']) > int(record['first_retry_seen_nanos'])
    receipt = receipt_review(receipt_bytes, request, hashlib.sha256(body).hexdigest())
    return {'request_id': request, 'actor_id': actor, 'source': source, 'target': target,
            'arguments': arguments, 'hmac_verified_locally': True, 'completed_receipt': receipt,
            'scope': 'Verified HMAC against temporary local test configuration; secret is not archived. '
                     'Independent binary receipt decoding confirms the identical request body digest and DONE response. '
                     'Factory v1 requests contain no deadline. Target queue timeout is verified by controlled-clock unit tests.'}
