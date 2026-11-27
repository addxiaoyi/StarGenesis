"""Independent decoder for the ASCII synthetic saga/audit fixtures, with no production imports."""
from pathlib import Path
import collections
import hashlib
import json
import struct
import uuid


class Reader:
    def __init__(self, data): self.data, self.offset = data, 0
    def take(self, count):
        assert 0 <= count <= len(self.data)-self.offset
        data=self.data[self.offset:self.offset+count];self.offset+=count;return data
    def number(self, fmt):return struct.unpack(fmt,self.take(struct.calcsize(fmt)))[0]
    def text(self):
        # All fields seeded by this fixture are non-NUL ASCII, a subset of Java modified UTF-8.
        raw=self.take(self.number('>H'));assert all(0 < n < 128 for n in raw);return raw.decode('ascii')
    def identity(self):return str(uuid.UUID(bytes=self.take(16)))
    def end(self):assert self.offset==len(self.data)


def sha(data):return hashlib.sha256(data).hexdigest()
def ident(number):return str(uuid.UUID(int=number))


def payload(data, maximum):
    assert 64 <= len(data) <= maximum
    assert hashlib.sha256(data[:-32]).digest()==data[-32:]
    return Reader(data[:-32])


def saga(data):
    r=payload(data,20*1024)
    assert (r.number('>I'),r.number('>I'))==(0x53475331,2)
    identity,initiator,provider=r.identity(),r.identity(),r.text()
    assert initiator==ident(900) and provider=='fixture-ledger'
    count=r.number('>i');assert count==2
    transfers=[(r.text(),r.text(),r.text(),r.number('>q')) for _ in range(count)]
    assert transfers==[('buyer','escrow','fixture:ore',12),('escrow','seller','fixture:ore',12)]
    state,cursor,revision,diagnostic=r.number('>B'),r.number('>i'),r.number('>q'),r.text();r.end()
    return dict(id=identity,initiator=initiator,provider=provider,transfers=transfers,state=state,cursor=cursor,
                revision=revision,diagnostic=diagnostic,sha256=sha(data))


def decision(data):
    r=payload(data,44*1024);assert r.number('>I')==0x53475231
    identity,reviewer,extension,version,artifact=[r.text() for _ in range(5)]
    before=saga(r.take(r.number('>i')));after=saga(r.take(r.number('>i')));r.end()
    assert before['id']==after['id'] and before['revision']==10 and after['revision']==11
    assert before['diagnostic']=='synthetic review fixture' and after['diagnostic']==''
    assert extension=='extension.recoveryfixture' and version=='1.0.0'
    return dict(id=identity,reviewer=reviewer,extension=extension,version=version,artifact=artifact,before=before,after=after)


def review(directory, raw):
    directory=Path(directory)
    final={}
    expected={1:(0x20,1),2:(0x30,1),3:(0x70,0),4:(0x30,2),5:(0x20,1),6:(0x20,1),7:(0x20,1),8:(0x20,1)}
    for path in (directory/'settlement-sagas').glob('*.saga'):
        decoded=saga(path.read_bytes());assert path.name==decoded['id']+'.saga'
        number=uuid.UUID(decoded['id']).int;assert number in expected
        assert (decoded['state'],decoded['cursor'])==expected[number] and decoded['revision']==11 and decoded['diagnostic']==''
        final[number]=decoded
    assert len(final)==8
    decisions=[];counts=collections.Counter()
    for path in (directory/'settlement-recovery').glob('*.review'):
        decoded=decision(path.read_bytes());assert path.name==decoded['id']+'.review'
        assert decoded['artifact']==raw['provider_sha256']
        number=uuid.UUID(decoded['before']['id']).int
        before_state,before_cursor={2:(0x40,1),3:(0x50,1),4:(0x50,2)}.get(number,(0x40,0))
        assert (decoded['before']['state'],decoded['before']['cursor'])==(before_state,before_cursor)
        assert decoded['after']==final[number]
        assert decoded['reviewer']==(raw['client_uuid'] if number==1 else 'CONSOLE')
        counts[number]+=1;decisions.append(decoded)
    assert counts==collections.Counter({1:1,2:1,3:1,4:1,5:2,6:1,7:1,8:1})
    final_audits={p.name:sha(p.read_bytes()) for p in (directory/'settlement-recovery').glob('*.review')}
    assert {row['name']:row['sha256'] for row in raw['audit_files']}==final_audits
    faults=raw['storage_read_faults'];assert set(faults)=={'journal_search_fault','data_search_fault'}
    before_five=next(row['before']['sha256'] for row in decisions if row['before']['id']==ident(5))
    for fault in faults.values():
        assert fault['mode']=='0600' and fault['saga_id']==ident(5)
        assert fault['queries_before']==fault['queries_after']
        assert fault['sagas_before']==fault['sagas_after']
        assert fault['audits_before']==fault['audits_after']
        assert len(fault['sagas_before'])==5 and len(fault['audits_before'])==4
        for n in range(1,6):assert fault['sagas_before'][ident(n)+'.saga']==(before_five if n==5 else final[n]['sha256'])
        for name,digest in fault['audits_before'].items():assert final_audits[name]==digest
    return {'sagas':8,'decisions':9,'exact_decision_successors_match_final_sagas':True,
            'two_cursor_write_attempt_decisions_preserved_for_saga_5':True,'both_access_fault_snapshots_unchanged':True,
            'no_observer_queries_during_access_faults':True,'final_sagas':final,
            'scope':'Independent SHA-256 and binary decoding of the ASCII synthetic fixture only; no provider truth or economic mutation acceptance.'}


if __name__=='__main__':
    import sys
    root=Path(sys.argv[1]);raw=json.loads(Path(sys.argv[2]).read_text())
    print(json.dumps(review(root,raw),indent=2))
