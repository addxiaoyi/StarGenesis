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


def packet(raw, secret=None):
    assert 100 <= len(raw) <= 8192
    if secret is not None: assert hmac.compare_digest(hmac.digest(secret,raw[:-32],'sha256'),raw[-32:])
    data=Reader(raw[:-32]);assert (data.number('>I'),data.number('>I'))==(0x53475250,1)
    assert (data.text(32,'>H'),data.text(32,'>H'))==('hub_a','hub_b')
    message,sender=data.identity(),data.identity();name=data.text(16,'>H');recipient=data.identity()
    assert name=='SgRelaySource' and data.text(127,'>H')=='genesis:protocol'
    payload=data.text(4096,'>H');created,expires=data.number('>q'),data.number('>q');data.end()
    assert expires-created==120000 and created>0
    return dict(message_id=message,sender=sender,recipient=recipient,payload=payload,created=created,expires=expires,
                packet_sha256=hashlib.sha256(raw).hexdigest(),hmac_verified=secret is not None)


def inbox(raw, owner=None):
    assert 60 <= len(raw) <= 4 * 1024 * 1024
    assert hashlib.sha256(raw[:-32]).digest() == raw[-32:]
    outer = Reader(raw[:-32])
    assert (outer.number('>I'), outer.number('>I')) == (0x53475053, 1)
    actual_owner = outer.identity()
    assert owner is None or actual_owner == owner
    owner = actual_owner
    assert outer.text(64, '>H') == 'protocol-inbox'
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


def record(raw):
    assert 60 <= len(raw) <= 4 * 1024 * 1024
    assert hashlib.sha256(raw[:-32]).digest() == raw[-32:]
    data=Reader(raw[:-32]);assert (data.number('>I'),data.number('>I'))==(0x53475053,1)
    owner,domain=data.identity(),data.text(64,'>H');fields={}
    for _ in range(data.count(8)):
        key=data.text(64,'>H');assert key not in fields
        fields[key]=data.take(data.count(1048576));assert fields[key]
    data.end()
    return owner,domain,fields


def checkpoint(raw):
    owner,domain,fields=record(raw)
    if not fields:return dict(owner=owner,domain=domain,empty=True)
    assert set(fields)=={domain+'-v1'}
    if domain=='protocol-inbox':return dict(inbox(raw,owner),domain=domain)
    assert domain=='protocol-chips'
    data=Reader(fields['protocol-chips-v1'])
    assert (data.number('>I'),data.number('>I'))==(0x53475043,1)
    assert data.identity()==owner
    unlocked=[data.text(127) for _ in range(data.count(64))]
    assert len(set(unlocked))==len(unlocked)
    equipped=data.text(127);assert not equipped or equipped in unlocked;data.end()
    return dict(owner=owner,domain=domain,unlocked=unlocked,equipped=equipped)
