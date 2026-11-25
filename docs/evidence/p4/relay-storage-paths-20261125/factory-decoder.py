"""Independent decoders for the fixed four-player factory path-recovery fixture."""
from pathlib import Path
import base64, hashlib, hmac, json, struct, uuid

sha = lambda value: hashlib.sha256(value).hexdigest()

class Reader:
    def __init__(self, raw): self.raw, self.offset = raw, 0
    def take(self, size):
        assert 0 <= size <= len(self.raw) - self.offset
        value = self.raw[self.offset:self.offset+size]; self.offset += size; return value
    def number(self, fmt): return struct.unpack(fmt, self.take(struct.calcsize(fmt)))[0]
    def text(self, fmt='>i', limit=4096):
        length = self.number(fmt); assert 0 <= length <= limit
        return self.take(length).decode('utf-8')
    def identity(self): return str(uuid.UUID(bytes=self.take(16)))
    def count(self, maximum=4096):
        count = self.number('>i'); assert 0 <= count <= maximum; return count
    def end(self): assert self.offset == len(self.raw)

class Writer:
    def __init__(self): self.raw = bytearray()
    def number(self, fmt, value): self.raw.extend(struct.pack(fmt, value))
    def text(self, value):
        raw = value.encode('utf-8'); self.number('>i',len(raw)); self.raw.extend(raw)

def offline(name): return str(uuid.UUID(bytes=hashlib.md5(('OfflinePlayer:'+name).encode()).digest(), version=3))
MEMBERS = sorted(offline(name) for name in ['SgRelaySource','SgRelayTarget','SgFactoryOne','SgFactoryTwo'])

def factory(encoded):
    assert 8 <= len(encoded) <= 2097152
    data, hashed = Reader(encoded), Writer()
    assert (data.number('>i'),data.number('>i')) == (0x53474643,2)
    def number(fmt):
        value = data.number(fmt); hashed.number(fmt,value); return value
    def text():
        value = data.text(); hashed.text(value); return value
    def count(maximum=4096):
        value = number('>i'); assert 0 <= value <= maximum; return value
    def evidence():
        world, tick, sequence = data.text(),data.number('>q'),data.number('>i')
        assert world == 'factory-main' and tick >= 0 and sequence >= 0
        value = f'sg:v1:{world}:{tick}:{sequence}'; hashed.text(value); return value
    world = text(); assert world == 'factory-main'
    assert [number('>q') for _ in range(3)] == [72000,24,1000]
    assert number('>i') == 64
    assert count(4) == 4
    members = [text() for _ in range(4)]; assert members == MEMBERS
    tick = number('>q'); number('>i')
    assert count(64) == 0, 'This independent fixture decoder expects no auction orders'
    balances = {}
    for _ in range(count(138)):
        account = text(); assert account not in balances
        resources = {}
        for _ in range(count(4)):
            resource, amount = text(), number('>q')
            assert resource not in resources and amount >= 0; resources[resource] = amount
        assert list(resources) == sorted(resources); balances[account] = resources
    assert list(balances) == sorted(balances)
    assert count() == 4096
    attempts = []
    for _ in range(count()):
        key = evidence(); source,target,resource = text(),text(),text(); amount = number('>q')
        state = data.number('>B'); assert 0 <= state <= 2; hashed.number('>i',state)
        attempts.append([key,source,target,resource,amount,state])
    assert len({item[0] for item in attempts}) == len(attempts)
    assert count(256) == 0
    seeded = number('>B'); assert seeded == 1
    jobs = []
    for _ in range(count(4)):
        jobs.append([text(),text(),number('>i'),number('>q'),number('>q')])
    actions = []
    for _ in range(count()):
        key,member,fingerprint = evidence(),text(),text()
        state = data.number('>B'); assert state <= 4; hashed.number('>i',state)
        actions.append([key,member,fingerprint,state])
    assert [a[0] for a in actions] == sorted({a[0] for a in actions})
    assert data.number('>q') == tick
    digest = data.text(); data.end(); assert sha(hashed.raw) == digest
    totals = {resource:sum(row.get(resource,0) for row in balances.values())
              for resource in ['factory:component','factory:credit','factory:ore','factory:polymer']}
    assert totals['factory:credit'] == 1000
    assert totals['factory:component'] + totals['factory:ore']*2 + totals['factory:polymer'] == 224
    return {'sha256':sha(encoded),'tick':tick,'state_hash':digest,'members':members,'balances':balances,
            'totals':totals,'attempts':len(attempts),'actions':len(actions),'jobs':len(jobs)}

def receipts(encoded):
    assert 44 <= len(encoded) <= 18*1024*1024 and sha(encoded[:-32]) == encoded[-32:].hex()
    data = Reader(encoded[:-32]); assert [data.number('>i'),data.number('>i')] == [0x53474649,1]
    result = {}
    for _ in range(data.count()):
        identity = data.identity(); assert identity not in result
        digest,state,response = data.take(32).hex(),data.number('>B'),data.text()
        assert state in [0,1] and (state == 1 or response == '')
        result[identity] = {'digest':digest,'state':state,'response':response}
    data.end(); return result

def roster(encoded):
    assert 44 <= len(encoded) <= 512 and sha(encoded[:-32]) == encoded[-32:].hex()
    data = Reader(encoded[:-32]); assert [data.number('>i'),data.number('>i')] == [0x53474f52,1]
    assert data.text() == 'path_team'; assert data.identity() == offline('SgRelayTarget')
    members = [data.identity() for _ in range(data.count(4))]; data.end()
    assert len(set(members)) == len(members) and offline('SgRelayTarget') in members
    return members

def packet(encoded, secret=None):
    assert 64 <= len(encoded) <= 8192
    if secret is not None: assert hmac.compare_digest(hmac.digest(secret,encoded[:-32],'sha256'),encoded[-32:])
    data=Reader(encoded[:-32]); assert [data.number('>i'),data.number('>i'),data.number('>B')] == [0x53474643,1,0]
    assert [data.text('>H',32),data.text('>H',32)] == ['hub_a','hub_b']
    identity,actor = data.identity(),data.identity(); count=data.number('>B'); assert 1 <= count <= 8
    arguments=[data.text('>H',512) for _ in range(count)]; data.end()
    assert actor == offline('SgRelaySource')
    return {'id':identity,'arguments':arguments,'digest':sha(encoded[:-32])}

def transaction(encoded, original, expected):
    assert sha(encoded[:-32]) == encoded[-32:].hex()
    data=Reader(encoded[:-32]); assert [data.number('>i'),data.number('>i')] == [0x53474654,1]
    assert data.identity() == expected['id'] and data.text('>H') == expected['digest']
    response=data.text('>H'); assert '虚拟工厂 factory-main' in response
    assert data.take(32).hex() == sha(original)
    after=data.take(data.count(2097152)); data.end(); assert after == original
    return {'sha256':sha(encoded),'response':response,'state':factory(after)}

def review(directory, raw, secret=None):
    directory=Path(directory); snapshots=raw['factory_path_snapshots']; decoded={}
    for label, records in snapshots.items():
        decoded[label]={}
        for name, record in records.items():
            path=directory/record['file']; encoded=path.read_bytes(); assert sha(encoded)==record['sha256']
            if name=='factory': decoded[label][name]=factory(encoded)
            elif name=='receipts': decoded[label][name]=receipts(encoded)
            elif name=='roster': decoded[label][name]=roster(encoded)
    assert decoded['roster-before']['roster']==[offline('SgRelayTarget')]
    assert sorted(decoded['roster-repaired']['roster'])==MEMBERS
    initial=decoded['paths-before']['factory']; assert initial['tick']==0 and initial['actions']==0
    original=(directory/snapshots['paths-before']['factory']['file']).read_bytes()
    previous=decoded['paths-before']['receipts']; assert len(raw['factory_path_requests'])==2
    reviewed=[]
    for record in raw['factory_path_requests']:
        suffix='dangling' if record['dangling'] else 'readable'
        failed,repaired=decoded['receipt-'+suffix+'-failed'],decoded['receipt-'+suffix+'-repaired']
        assert failed['factory']==repaired['factory']==initial and failed['receipts']==previous
        assert record['receipt_before']==snapshots['receipt-'+suffix+'-failed']['receipts']['sha256']
        assert record['receipt_after']==snapshots['receipt-'+suffix+'-repaired']['receipts']['sha256']
        encoded=base64.b64decode(record['packet_base64'],validate=True); assert sha(encoded)==record['packet_sha256']
        request=packet(encoded,secret); assert request['id']==record['request_id'] and request['arguments']==['status']
        wal=transaction((directory/snapshots['receipt-'+suffix+'-failed']['transaction']['file']).read_bytes(),original,request)
        updated=repaired['receipts']; assert set(updated)==set(previous)|{request['id']}
        assert all(updated[k]==v for k,v in previous.items())
        assert updated[request['id']]=={'digest':request['digest'],'state':1,'response':wal['response']}
        reviewed.append({'request':request,'transaction_sha256':wal['sha256'],'receipt_count':len(updated)})
        previous=updated
    final=factory((directory/'hub_b/plugins/StarGenesis/factory-v1.checkpoint').read_bytes())
    assert final['tick']==5 and final['jobs']==0 and final['actions']==2
    assert final['balances']['player:'+offline('SgRelaySource').replace('-','')]['factory:component']==28
    final_receipts=receipts((directory/'hub_b/plugins/StarGenesis/factory-relay/inbox-v1.checkpoint').read_bytes())
    assert all(item['state']==1 and item['response'] for item in final_receipts.values())
    assert all(final_receipts[key]==value for key,value in previous.items())
    return {'snapshot_files':sum(map(len,snapshots.values())),'decoded_snapshots':decoded,
            'request_bindings':reviewed,'final':final,'final_receipts':len(final_receipts),
            'hmac_verified_locally':secret is not None,'state_hashes_independently_recomputed':True}
