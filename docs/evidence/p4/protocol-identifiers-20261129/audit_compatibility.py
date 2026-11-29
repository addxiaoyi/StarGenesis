"""Independent identifier boundary, format, hash and recovery evidence audit."""
from pathlib import Path
import hashlib, json, re, sys, tarfile
from protocol_review import Reader, packet, acknowledgement

BASE=Path(sys.argv[1]).resolve()
sha=lambda value:hashlib.sha256(value).hexdigest()
grammar=re.compile(r'[a-z][a-z0-9_-]{0,31}:[a-z0-9][a-z0-9_./-]{0,94}')
A='00000000-0000-0000-0000-000000000001'
B='00000000-0000-0000-0000-000000000002'
ID='00000000-0000-0000-0000-000000000003'

def text(data):
    value=data.text(127)
    assert grammar.fullmatch(value)
    return value

def message(data):
    sequence,sent,expiry=(data.number('>q') for _ in range(3))
    sender,recipient=data.identity(),data.identity()
    protocol,payload=text(data),data.text(4096)
    assert sequence>=0 and 0<=sent<expiry and sender!=recipient and payload
    return dict(sequence=sequence,sent=sent,expiry=expiry,sender=sender,recipient=recipient,protocol=protocol,payload=payload)

def chip(raw,id):
    data=Reader(raw); assert (data.number('>I'),data.number('>I'))==(0x53475043,1)
    assert data.identity()==A and data.count(64)==1
    assert text(data)==id and text(data)==id;data.end()

def mailbox(raw,id):
    data=Reader(raw);assert (data.number('>I'),data.number('>I'))==(0x5347504d,1)
    assert data.number('>q')==0 and data.count(64)==2
    assert [data.identity() for _ in range(data.count(256))]==[A,B]
    permissions={}
    for _ in range(data.count(256)):
        who=data.identity();assert who not in permissions
        permissions[who]=[text(data) for _ in range(data.count(64))]
    assert permissions=={A:[id],B:[id]}
    sequences={}
    for _ in range(data.count(256)):
        who=data.identity();assert who not in sequences
        sequences[who]=data.number('>i')
    assert sequences=={A:1,B:1}
    messages=[message(data) for _ in range(data.count(4096))];data.end()
    assert len(messages)==2
    for msg in messages:
        assert msg['protocol']==id and msg['sequence']==msg['sent']==0
        assert msg['payload']==('first界🚀' if msg['sender']==A else 'reply')
        assert msg['expiry']==(10 if msg['sender']==A else 5)

def inbox(raw,id,digest,cleared):
    data=Reader(raw);assert (data.number('>I'),data.number('>I'))==(0x53475049,3)
    assert data.identity()==B and data.count(128)==(0 if cleared else 1)
    if not cleared:
        msg=message(data)
        assert msg==dict(sequence=3,sent=1,expiry=100,sender=A,recipient=B,protocol=id,payload='first界🚀')
        assert data.text(16)=='_Player012345678' and data.identity()==ID
    assert data.count(1700)==1 and data.identity()==ID and data.number('>q')==100
    assert data.number('>B')==1 and data.take(32).hex()==digest;data.end()

def audit():
    boundaries={variant:[json.loads(line) for line in (BASE/variant/'boundary.jsonl').read_text().splitlines()]
                for variant in ['baseline','java21','java25']}
    for variant,rows in boundaries.items():
        assert len(rows)==30
        for row in rows:
            if row['length']<=127:
                assert row.get('accepted',row.get('value')) is True
            elif row['operation']=='register-mutated':assert row['value']==(variant=='baseline')
            elif variant!='baseline':assert row['accepted'] is False
            else:assert row['accepted']==(row['operation'] in ['definition','chip-model','message-model','relay-model','register'])
    assert boundaries['java21']==boundaries['java25']
    datasets={}
    for variant in ['baseline','java21','java25']:
        archive_path=BASE/variant/'compatibility.tar.gz'
        if archive_path.exists():
            with tarfile.open(archive_path) as archive:
                datasets[variant]={m.name:archive.extractfile(m).read() for m in archive.getmembers() if m.isfile()}
        else:
            directory=BASE/variant/'compatibility'
            datasets[variant]={str(p.relative_to(directory)):p.read_bytes() for p in directory.rglob('*') if p.is_file()}
    samples=sorted({name.split('/')[0] for name in datasets['baseline']});assert len(samples)==31
    files=0;documents=0;packets=0;states=0
    for sample in samples:
        expected_names={name for name in datasets['baseline'] if name.startswith(sample+'/')}
        for variant in ['java21','java25']:
            assert {name for name in datasets[variant] if name.startswith(sample+'/')}==expected_names
            for name in expected_names:assert datasets['baseline'][name]==datasets[variant][name],(variant,name)
        for variant in ['baseline','java21','java25']:
            read=lambda name:datasets[variant][sample+'/'+name]
            id=read('id.txt').decode();assert len(id)<=127 and grammar.fullmatch(id)
            chip(read('chip.bin'),id)
            mailbox(read('mailbox.bin'),id)
            request=packet(read('wire.bin'),bytes(32))
            assert request['protocol']==id and request['id']==ID and request['sender']==A and request['owner']==B
            response=acknowledgement(read('ack.bin'),bytes(32))
            assert response['id']==ID and response['request_digest']==request['request_digest'] and response['accepted']
            assert (response['source'],response['target'])==(request['target'],request['source'])
            inbox(read('inbox.bin'),id,request['request_digest'],False)
            inbox(read('cleared.bin'),id,request['request_digest'],True)
            states+=4;packets+=2;files+=len(expected_names)
            if sample+'/definition.json' in datasets[variant]:
                doc=json.loads(read('definition.json'));digest=doc['metadata'].pop('hash')
                assert doc['metadata']['id']['value']==id
                assert sha(json.dumps(doc,sort_keys=True,ensure_ascii=False,separators=(',',':')).encode())==digest
                documents+=1
    return dict(passed=True,cases_per_build=31,boundary_rows=90,files=files,states=states,authenticated_packets=packets,documents=documents,
                preserved=['127-byte IDs','legacy envelope dot/slash syntax','canonical state and signed bytes','receipt request digests'],
                intentional_change='128-byte protocol IDs rejected at construction/registration, before mutation or encoding')

print(json.dumps(audit(),indent=2))
