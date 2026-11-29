"""Independent ASCII room decoder and arena/1 hash reconstruction for the saved fixtures."""
import collections,copy,hashlib,json,struct,sys,uuid
from pathlib import Path
class Reader:
 def __init__(self,data):self.data,self.at=data,0
 def take(self,n):
  assert 0<=n<=len(self.data)-self.at
  value=self.data[self.at:self.at+n];self.at+=n;return value
 def number(self,fmt):return struct.unpack(fmt,self.take(struct.calcsize(fmt)))[0]
 def text(self):return self.take(self.number('>H')).decode('ascii')
 def identity(self):return str(uuid.UUID(bytes=self.take(16)))
 def mapping(self,maximum,value):
  count=self.number('>B');assert 0<=count<=maximum;result={}
  for _ in range(count):
   key=self.text();assert key not in result;result[key]=value()
  assert list(result)==sorted(result);return result
 def end(self):assert self.at==len(self.data)
def decode(encoded):
 assert len(encoded)<=32768 and hashlib.sha256(encoded[:-32]).digest()==encoded[-32:]
 r=Reader(encoded[:-32]);format=r.number('>i');assert format==2
 result=dict(id=r.identity(),host=r.identity(),reference=[r.text(),r.text(),r.take(32).hex()],started=bool(r.number('>B')))
 result['seats']=r.mapping(64,r.identity);result['pending']=r.mapping(64,lambda:r.number('>B'))
 result['tick']=r.number('>q');result['stateHash']=r.take(32).hex()
 result['positions']=r.mapping(64,lambda:[r.number('>i'),r.number('>i')]);result['points']=r.mapping(8,lambda:r.number('>q'))
 result['revision']=r.number('>q');r.end()
 assert 0<=result['revision']<2**63-1 and len(set(result['seats'].values()))==len(result['seats'])
 assert result['pending'].keys()<=result['seats'].keys()<=result['positions'].keys()
 assert all(0<=a<5 for a in result['pending'].values())
 if result['started']:assert result['seats'].keys()==result['positions'].keys() and result['host'] in result['seats'].values()
 else:assert result['tick']==0 and not result['pending']
 return result
def positions(rules):return {f"{team['id']}:{i+1}":[cell['x'],cell['y']] for team in rules['layout']['teams'] for i,cell in enumerate(team['spawns'])}
def state_hash(state,rules):
 assert state['reference']==[rules['metadata']['id']['value'],rules['metadata']['version'],rules['metadata']['hash']]
 tick=state['tick'];assert 0<=tick<=rules['durationSteps']
 assert state['positions'].keys()==positions(rules).keys()
 assert len(set(map(tuple,state['positions'].values())))==len(state['positions'])
 obstacles={(c['x'],c['y']) for c in rules['layout']['obstacles']}
 for p in state['positions'].values():assert 0<=p[0]<rules['width'] and 0<=p[1]<rules['height'] and tuple(p) not in obstacles
 occupied={tuple(p):unit.split(':')[0] for unit,p in state['positions'].items()}
 control=[occupied.get((cell['x'],cell['y'])) for cell in rules['layout']['objectives']]
 counts=collections.Counter(control);teams=sorted(team['id'] for team in rules['layout']['teams'])
 assert sorted(state['points'])==teams and all(0<=value<=tick*len(control) for value in state['points'].values())
 assert sum(state['points'].values())<=tick*len(control)
 qualifying=[]
 for team in teams:
  satisfied=[(counts[team] if cond['metric']=='CONTROLLED_OBJECTIVES' else state['points'][team])>=cond['threshold'] for cond in rules['victory']['conditions']]
  if (all(satisfied) if rules['victory']['combination']=='ALL' else any(satisfied)):qualifying.append(team)
 outcome,winners=0,[]
 if tick>0 and qualifying:outcome,winners=(1,qualifying) if len(qualifying)==1 else (2,[])
 elif tick==rules['durationSteps']:
  best=max((state['points'][team],counts[team]) for team in teams)
  ranked=[team for team in teams if (state['points'][team],counts[team])==best]
  outcome,winners=(1,ranked) if len(ranked)==1 else (2,[])
 if outcome:assert not state['pending']
 value=bytearray()
 def num(fmt,*items):value.extend(struct.pack(fmt,*items))
 def text(item):
  raw=item.encode('ascii');num('>H',len(raw));value.extend(raw)
 for item in ['arena/1',*state['reference']]:text(item)
 num('>qqii',rules['durationSteps'],tick,rules['width'],rules['height'])
 num('>i',len(rules['layout']['obstacles']))
 for cell in rules['layout']['obstacles']:num('>ii',cell['x'],cell['y'])
 num('>ii',int(rules['victory']['combination']=='ALL'),len(rules['victory']['conditions']))
 for cond in rules['victory']['conditions']:num('>ii',int(cond['metric']=='OBJECTIVE_POINTS'),cond['threshold'])
 num('>ii',outcome,len(winners))
 for team in winners:text(team)
 num('>i',len(state['positions']))
 for unit,p in sorted(state['positions'].items()):text(unit);text(unit.split(':')[0]);num('>ii',*p)
 num('>i',len(teams))
 for team in teams:text(team);num('>iq',counts[team],state['points'][team])
 num('>i',len(control))
 for cell,team in zip(rules['layout']['objectives'],control):
  num('>iiB',cell['x'],cell['y'],int(team is not None))
  if team:text(team)
 assert hashlib.sha256(value).hexdigest()==state['stateHash']
 return outcome

def packet(raw, secret=None):
 import hmac
 assert 64 <= len(raw) <= 8192
 if secret is not None:assert hmac.compare_digest(hmac.digest(secret,raw[:-32],'sha256'),raw[-32:])
 reader=Reader(raw[:-32]);assert reader.number('>i')==0x53474143
 version=reader.number('>i');assert version in (1,2,3)
 assert reader.number('>B')==0
 source,target=reader.text(),reader.text();authority='' if version==1 else reader.text()
 identity,actor=reader.identity(),reader.identity();created,expires=reader.number('>q'),reader.number('>q')
 count=reader.number('>B');assert 1<=count<=8
 arguments=[reader.text() for _ in range(count)];reader.end()
 assert source!=target and {source,target}<={'hub_a','hub_b'} and expires-created==30000
 if version==3:assert authority=='runtime_test'
 return dict(request_id=identity,actor=actor,source=source,target=target,authority=authority,version=version,
  created=created,expires=expires,arguments=arguments,packet_sha256=hashlib.sha256(raw).hexdigest(),hmac_verified=secret is not None)
