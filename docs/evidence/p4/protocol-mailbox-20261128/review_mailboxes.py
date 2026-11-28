"""Independent bounded big-endian decoder and trace oracle; no Java production code."""
import collections, hashlib, json, re, struct, sys, uuid
from pathlib import Path
base=Path(sys.argv[1]).resolve() if len(sys.argv)>1 else Path(__file__).resolve().parent
class Reader:
 def __init__(self,data):self.data,self.pos=data,0
 def take(self,n):
  assert 0<=n<=len(self.data)-self.pos
  value=self.data[self.pos:self.pos+n];self.pos+=n;return value
 def integer(self):return struct.unpack('>i',self.take(4))[0]
 def long(self):return struct.unpack('>q',self.take(8))[0]
 def agent(self):return str(uuid.UUID(bytes=self.take(16)))
 def string(self):return self.take(self.integer()).decode('utf-8')
 def count(self,lo,hi):
  count=self.integer();assert lo<=count<=hi;return count
 def end(self):assert self.pos==len(self.data)
def order(message):return message['recipient'],message['sender'],message['sent'],message['sequence']
def decode(path):
 r=Reader(path.read_bytes());assert r.integer()==0x5347504d and r.integer()==1
 tick,sends=r.long(),r.integer();assert tick>=0 and 0<=sends<=64
 participants=[r.agent() for _ in range(r.count(1,256))];assert participants==sorted(set(participants))
 permissions={}
 for _ in range(r.count(0,len(participants))):
  agent=r.agent();assert agent in participants and agent not in permissions
  grants=[r.string() for _ in range(r.count(0,64))];assert grants==sorted(set(grants))
  assert all(re.fullmatch(r'[a-z][a-z0-9_-]{0,31}:[a-z0-9][a-z0-9_./-]{0,94}',s) for s in grants)
  permissions[agent]=grants
 sequences={}
 for _ in range(r.count(0,len(participants))):
  agent=r.agent();assert agent in participants and agent not in sequences
  number=r.integer();assert 1<=number<=64;sequences[agent]=number
 assert sum(sequences.values())==sends
 messages=[];identities=set();counts=collections.Counter()
 for _ in range(r.count(0,4096)):
  m=dict(sequence=r.long(),sent=r.long(),expires=r.long(),sender=r.agent(),recipient=r.agent(),protocol=r.string(),payload=r.string())
  assert 0<=m['sequence']<64 and 0<=m['sent']<=tick<m['expires']<=m['sent']+72000
  assert m['sender']!=m['recipient'] and all(m[k] in participants and m['protocol'] in permissions.get(m[k],[]) for k in ['sender','recipient'])
  assert m['payload'].strip() and len(m['payload'].encode())<=4096
  identity=m['sender'],m['sent'],m['sequence'];assert identity not in identities;identities.add(identity)
  if m['sent']==tick:assert m['sequence']<sequences[m['sender']]
  counts[m['recipient']]+=1;assert counts[m['recipient']]<=128
  messages.append(m)
 assert messages==sorted(messages,key=order);r.end()
 return dict(tick=tick,sends=sends,participants=participants,permissions=permissions,sequences=sequences,messages=messages)
def aid(n):return str(uuid.UUID(int=n))
def delivery(m,status):
 reason='DELIVERED' if status=='DELIVERED' else 'MESSAGE_EXPIRED'
 return f"ProtocolDelivery[message=ProtocolMessage[sequence={m['sequence']}, sentAt={m['sent']}, expiresAt={m['expires']}, sender=AgentId[value={m['sender']}], recipient=AgentId[value={m['recipient']}], protocolId={m['protocol']}, payload={m['payload']}], status={status}, reason={reason}]"
validated=0;transitions=0;delivery_count=0
for kind in ['none','mixed','all']:
 initial=decode(base/'inputs'/(kind+'.mailbox'));validated+=1
 assert initial['tick']==64 and initial['sends']==0 and len(initial['messages'])==4096
 for m in initial['messages']:
  index=int(m['payload'].removeprefix('message-'))
  assert m['recipient']==aid(100+index//128) and m['sender']==aid(2 if index%2==0 else 1)
  assert m['sent']==index//64 and m['sequence']==index%64//2
  assert m['expires']==(1000 if kind=='none' else 65 if kind=='all' or index%2==0 else 67)
 state=dict(initial);trace=['acknowledged=64+128'];expected=[dict(state)]
 first=[m for m in state['messages'] if m['recipient']==aid(100)]
 acknowledged=first[::2]+[m for m in state['messages'] if m['recipient']==aid(101)]
 state['messages']=[m for m in state['messages'] if m not in acknowledged];expected.append(dict(state))
 drained=[m for m in state['messages'] if m['recipient']==aid(102)]
 trace.extend(delivery(m,'DELIVERED') for m in drained)
 state['messages']=[m for m in state['messages'] if m['recipient']!=aid(102)];expected.append(dict(state))
 for _ in range(3):
  state['tick']+=1;state['sends']=0;state['sequences']={}
  expired=[m for m in state['messages'] if m['expires']<=state['tick']]
  trace.extend(delivery(m,'EXPIRED') for m in expired)
  state['messages']=[m for m in state['messages'] if m['expires']>state['tick']];expected.append(dict(state))
 trace.extend(delivery(m,'DELIVERED') for m in state['messages'])
 state['messages']=[];expected.append(dict(state))
 for version in ['old','new','new25']:
  for index,wanted in enumerate(expected):
   actual=decode(base/('trace-'+version)/f'{kind}-{index}.mailbox');validated+=1;transitions+=1
   assert actual==wanted,(kind,version,index)
  observed=(base/('trace-'+version)/(kind+'.trace')).read_text().splitlines()
  assert observed==trace,(kind,version);delivery_count+=len(trace)-1
summary=dict(passed=True,independently_decoded_checkpoints=validated,verified_trace_states=transitions,verified_deliveries=delivery_count,trace_files=9)
print(json.dumps(summary,indent=2))
