"""Independent bounded parsers; no plugin imports or production codec calls."""
import hashlib,hmac,re,struct,uuid
class Reader:
    def __init__(self,raw):self.raw,self.offset=raw,0
    def take(self,size):
        assert 0<=size<=len(self.raw)-self.offset
        value=self.raw[self.offset:self.offset+size];self.offset+=size;return value
    def number(self,fmt):return struct.unpack(fmt,self.take(struct.calcsize(fmt)))[0]
    def count(self,maximum,fmt='>i'):
        value=self.number(fmt);assert 0<=value<=maximum;return value
    def text(self,maximum,fmt='>i'):return self.take(self.count(maximum,fmt)).decode('utf-8')
    def identity(self):return str(uuid.UUID(bytes=self.take(16)))
    def end(self):assert self.offset==len(self.raw)
sha=lambda b:hashlib.sha256(b).hexdigest()
def authenticate(raw,secret):
    if secret is not None:assert hmac.compare_digest(hmac.digest(secret,raw[:-32],'sha256'),raw[-32:])
def packet(raw,secret=None):
    assert 100<=len(raw)<=8192;authenticate(raw,secret)
    data=Reader(raw[:-32]);assert (data.number('>I'),data.number('>I'))==(0x53475250,1)
    source,target=data.text(32,'>H'),data.text(32,'>H')
    assert source!=target and all(re.fullmatch('[a-z0-9][a-z0-9_-]{0,31}',s) for s in [source,target])
    message,sender=data.identity(),data.identity();name=data.text(16,'>H');owner=data.identity()
    protocol,payload=data.text(127,'>H'),data.text(4096,'>H');created,expires=data.number('>q'),data.number('>q');data.end()
    assert re.fullmatch('[A-Za-z0-9_]{1,16}',name) and sender!=owner and payload and 0<=created<expires<=created+120000
    return dict(source=source,target=target,id=message,sender=sender,name=name,owner=owner,protocol=protocol,payload=payload,
        created=created,expires=expires,packet_sha256=sha(raw),request_digest=sha(raw[:-32]))
def acknowledgement(raw,secret=None):
    assert 69<=len(raw)<=256;authenticate(raw,secret)
    data=Reader(raw[:-32]);assert data.number('>I')==0x53475241
    version=data.number('>I');assert version in [1,2]
    source,target=data.text(32,'>B'),data.text(32,'>B');message=data.identity()
    digest=data.take(32).hex() if version==2 else None
    accepted=data.number('>B');assert accepted in [0,1]
    at=data.number('>q');assert at>=0;data.end()
    return dict(version=version,source=source,target=target,id=message,request_digest=digest,accepted=bool(accepted),at=at,packet_sha256=sha(raw))
def record(raw):
    assert 60<=len(raw)<=4*1024*1024 and hashlib.sha256(raw[:-32]).digest()==raw[-32:]
    data=Reader(raw[:-32]);assert (data.number('>I'),data.number('>I'))==(0x53475053,1)
    owner,domain=data.identity(),data.text(64,'>H');fields={}
    for _ in range(data.count(8)):
        key=data.text(64,'>H');assert key not in fields
        fields[key]=data.take(data.count(1048576));assert fields[key]
    data.end();return owner,domain,fields
def checkpoint(raw):
    owner,domain,fields=record(raw)
    if not fields:return dict(owner=owner,domain=domain,empty=True)
    assert set(fields)=={domain+'-v1'}
    data=Reader(fields[domain+'-v1']);magic,version=data.number('>I'),data.number('>I');assert data.identity()==owner
    if domain=='protocol-chips':
        assert (magic,version)==(0x53475043,1)
        unlocked=[data.text(127) for _ in range(data.count(64))];assert len(set(unlocked))==len(unlocked)
        equipped=data.text(127);assert not equipped or equipped in unlocked;data.end()
        return dict(owner=owner,domain=domain,unlocked=unlocked,equipped=equipped)
    assert domain=='protocol-inbox' and magic==0x53475049 and version in [1,2,3]
    assert len(data.raw)<=655360
    entries,identities=[],set()
    for _ in range(data.count(128)):
        sequence,sent,expires=(data.number('>q') for _ in range(3));sender,recipient=data.identity(),data.identity()
        protocol,payload,name,session=data.text(127),data.text(4096),data.text(16),data.identity()
        assert sequence>=0 and 0<=sent<expires and recipient==owner
        identity=(session,sender,sent,sequence);assert identity not in identities;identities.add(identity)
        entries.append(dict(sequence=sequence,sender=sender,recipient=recipient,name=name,sent=sent,expires=expires,
            payload=payload,protocol=protocol,session=session))
    receipts={}
    if version>=2:
        for _ in range(data.count(1700)):
            identity,expiry=data.identity(),data.number('>q');assert identity not in receipts and expiry>=0
            binding=data.number('>B') if version==3 else 0;assert binding in [0,1]
            receipts[identity]=dict(expires=expiry,request_digest=data.take(32).hex() if binding else None)
    data.end();return dict(owner=owner,domain=domain,version=version,entries=entries,receipts=receipts)
