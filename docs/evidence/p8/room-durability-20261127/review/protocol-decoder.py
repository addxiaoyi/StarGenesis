"""Independent bounded decoding for protocol queue runtime snapshots and temporary signed packets."""
import base64
import hashlib
import hmac
import struct
import uuid


class Reader:
    def __init__(self, raw):
        self.raw, self.offset = raw, 0

    def take(self, size):
        assert 0 <= size <= len(self.raw) - self.offset
        value = self.raw[self.offset:self.offset + size]
        self.offset += size
        return value

    def number(self, fmt):
        return struct.unpack(fmt, self.take(struct.calcsize(fmt)))[0]

    def count(self, maximum, fmt='>i'):
        value = self.number(fmt)
        assert 0 <= value <= maximum
        return value

    def text(self, maximum, fmt='>i'):
        return self.take(self.count(maximum, fmt)).decode('utf-8')

    def identity(self):
        return str(uuid.UUID(bytes=self.take(16)))

    def end(self):
        assert self.offset == len(self.raw)


def packet(record, secret, sender, recipient):
    raw = base64.b64decode(record['encoded'], validate=True)
    assert 100 <= len(raw) <= 8192 and hashlib.sha256(raw).hexdigest() == record['sha256']
    if secret is not None:
        assert hmac.compare_digest(hmac.digest(secret, raw[:-32], 'sha256'), raw[-32:])
    data = Reader(raw[:-32])
    assert (data.number('>I'), data.number('>I')) == (0x53475250, 1)
    assert (data.text(32, '>H'), data.text(32, '>H')) == ('hub_a', 'hub_b')
    message = data.identity()
    assert message == record['message_id'] and data.identity() == sender
    assert data.text(16, '>H') == 'SgRelaySource' and data.identity() == recipient
    assert data.text(127, '>H') == 'genesis:protocol'
    payload = data.text(4096, '>H')
    assert payload == '8:sequence=2:' + str(record['sequence'])
    created, expires = data.number('>q'), data.number('>q')
    assert created > 0 and expires - created == 120_000
    data.end()
    return {'message_id': message, 'sender': sender, 'recipient': recipient, 'payload': payload,
            'created_at_millis': created, 'expires_at_millis': expires, 'lifetime_millis': expires - created,
            'packet_sha256': record['sha256'], 'hmac_verified_against_temporary_local_test_key': secret is not None}


def inbox(path, owner):
    raw = path.read_bytes()
    assert 60 <= len(raw) <= 4 * 1024 * 1024
    assert hashlib.sha256(raw[:-32]).digest() == raw[-32:]
    outer = Reader(raw[:-32])
    assert (outer.number('>I'), outer.number('>I')) == (0x53475053, 1)
    assert outer.identity() == owner and outer.text(64, '>H') == 'protocol-inbox'
    assert outer.count(8) == 1
    field = outer.text(64, '>H')
    assert field == 'protocol-inbox-v1'
    encoded = outer.take(outer.count(600_000))
    outer.end()
    data = Reader(encoded)
    assert (data.number('>I'), data.number('>I')) == (0x53475049, 2)
    assert data.identity() == owner
    entries, identities = [], set()
    for _ in range(data.count(128)):
        sequence, sent, expires = (data.number('>q') for _ in range(3))
        sender, recipient = data.identity(), data.identity()
        protocol, payload, name, session = data.text(127), data.text(4096), data.text(16), data.identity()
        assert sequence >= 0 and 0 <= sent < expires and recipient == owner and protocol == 'genesis:protocol'
        identity = (session, sender, sent, sequence)
        assert identity not in identities
        identities.add(identity)
        entries.append({'sequence': sequence, 'sender': sender, 'recipient': recipient, 'sender_name': name,
                        'sent_at': sent, 'expires_at': expires, 'payload': payload, 'session_id': session})
    receipts = {}
    for _ in range(data.count(1700)):
        identity, expires = data.identity(), data.number('>q')
        assert identity not in receipts and expires >= 0
        receipts[identity] = expires
    data.end()
    return {'file_sha256': hashlib.sha256(raw).hexdigest(), 'owner': owner, 'entries': entries, 'receipts': receipts}


def review(directory, admission, secret):
    snapshots = {name: inbox(directory / 'protocol-task-checkpoints' / (name + '.state'), admission['recipient_id'])
                 for name in admission['checkpoints']}
    expected = {'initial': 0, 'after_floods': 0, 'after_local_rejections': 0, 'local_committed': 1,
                'local_cleared': 0, 'recipient_blocked': 0, 'recipient_committed': 1, 'recipient_cleared': 0,
                'recipient_replayed': 0, 'carrier_blocked': 0, 'carrier_committed': 1, 'final_cleared': 0}
    assert set(snapshots) == set(expected)
    for name, decoded in snapshots.items():
        assert decoded['file_sha256'] == admission['checkpoints'][name]
        assert len(decoded['entries']) == expected[name]
    for names in [('initial', 'after_floods', 'after_local_rejections'), ('local_cleared', 'recipient_blocked'),
                  ('recipient_cleared', 'recipient_replayed', 'carrier_blocked')]:
        assert len({snapshots[name]['file_sha256'] for name in names}) == 1
    assert snapshots['initial']['receipts'] == snapshots['local_committed']['receipts'] == snapshots['local_cleared']['receipts']
    local = snapshots['local_committed']['entries'][0]
    assert local['sender'] == admission['local_sender_id'] and local['payload'] == '8:sequence=2:45'
    packets = [packet(record, secret, admission['sender_id'], admission['recipient_id']) for record in admission['packets']]
    assert len(packets) == 2 and [row['payload'] for row in packets] == ['8:sequence=2:46', '8:sequence=2:47']
    for signed, committed, cleared in zip(packets, ['recipient_committed', 'carrier_committed'], ['recipient_cleared', 'final_cleared']):
        delivered = snapshots[committed]['entries'][0]
        assert delivered['session_id'] == signed['message_id'] and delivered['sender'] == signed['sender']
        assert delivered['sent_at'] == signed['created_at_millis'] and delivered['expires_at'] == signed['expires_at_millis']
        assert delivered['payload'] == signed['payload']
        assert snapshots[committed]['receipts'] == snapshots[cleared]['receipts']
        assert snapshots[committed]['receipts'][signed['message_id']] == signed['expires_at_millis']
    for signed in packets:
        assert snapshots['final_cleared']['receipts'][signed['message_id']] == signed['expires_at_millis']
    return {'snapshots': snapshots, 'packets': packets,
            'scope': 'Independently decodes owner, checksum, entries, message UUIDs and receipts. '
                     'Verifies original HMAC and 120-second lifetime with temporary local keys, which are not archived. '
                     'Does not infer human, power-loss or performance acceptance.'}


def review_storage(directory, raw, secret=None):
    admission = raw['protocol_task_admission']
    baseline = dict(admission)
    baseline['checkpoints'] = {name: value for name, value in admission['checkpoints'].items()
                               if not name.startswith('storage_')}
    baseline['packets'] = admission['packets'][:2]
    reviewed = review(directory, baseline, secret)
    extra = {name: inbox(directory / 'protocol-task-checkpoints' / (name + '.state'), admission['recipient_id'])
             for name in admission['checkpoints'] if name.startswith('storage_')}
    assert set(extra) == {'storage_outbox-directory_blocked', 'storage_packet-file_blocked',
                         'storage_relay-directory_blocked', 'storage_repaired', 'storage_cleared', 'storage_replayed'}
    assert len(admission['packets']) == 3
    signed = packet(admission['packets'][2], secret, admission['sender_id'], admission['recipient_id'])
    assert signed['payload'] == '8:sequence=2:49'
    storage = raw['protocol_storage_access']
    assert storage['message_id'] == signed['message_id']
    assert storage['packet_sha256'] == signed['packet_sha256']
    assert storage['packet'] == admission['packets'][2]['encoded']
    for name, decoded in extra.items():
        assert decoded['file_sha256'] == admission['checkpoints'][name]
        assert decoded['receipts'][signed['message_id']] == signed['expires_at_millis']
    one_message = ['storage_outbox-directory_blocked', 'storage_packet-file_blocked',
                   'storage_relay-directory_blocked', 'storage_repaired']
    assert len({extra[name]['file_sha256'] for name in one_message}) == 1
    for name in one_message:
        entry, = extra[name]['entries']
        assert entry['session_id'] == signed['message_id'] and entry['sender'] == signed['sender']
        assert entry['recipient'] == signed['recipient'] and entry['payload'] == signed['payload']
        assert entry['sent_at'] == signed['created_at_millis'] and entry['expires_at'] == signed['expires_at_millis']
    assert extra['storage_cleared']['entries'] == extra['storage_replayed']['entries'] == []
    assert extra['storage_cleared'] == extra['storage_replayed']
    assert extra['storage_cleared']['receipts'] == extra['storage_repaired']['receipts']
    expected_receipts = dict(reviewed['snapshots']['final_cleared']['receipts'])
    expected_receipts[signed['message_id']] = signed['expires_at_millis']
    assert extra['storage_repaired']['receipts'] == expected_receipts
    assert storage['final_checkpoint'] == extra['storage_replayed']['file_sha256']
    faults = storage['faults']
    assert len(faults) == 3
    before = reviewed['snapshots']['final_cleared']['file_sha256']
    for fault, name, mode in zip(faults, ['outbox-directory', 'packet-file', 'relay-directory'], ['600', '0', '600']):
        after = extra['storage_' + name + '_blocked']['file_sha256']
        assert fault == dict(name=name, mode=mode, target_before=before, target_after=after, target_messages=1,
                            no_terminal_reply=True, acknowledgement_read_rejected=True, dispatch_read_rejected=True)
        assert storage['snapshots'][name] == after
        before = after
    reviewed['snapshots'].update(extra)
    reviewed['packets'].append(signed)
    reviewed['storage_faults'] = faults
    reviewed['scope'] = ('Independent snapshot decoding, checksums, exact packet/message identity and original 120-second '
                         'lifetime, one committed entry through repeated acknowledgements, retained deduplication after clear. '
                         'HMAC is checked only when a local temporary test key is supplied; the key is never archived. '
                         'Console retransmission bypasses reading the denied source outbox but uses the production carrier, '
                         'Velocity, target verification and source acknowledgement callback. No human or power-loss acceptance.')
    return reviewed
