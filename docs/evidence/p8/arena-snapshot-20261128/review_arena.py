"""Independent ASCII room decoder and arena/1 hash reconstruction for the saved fixtures."""
import collections,copy,hashlib,json,struct,sys,uuid
from pathlib import Path
base=Path(sys.argv[1]).resolve() if len(sys.argv)>1 else Path(__file__).resolve().parent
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
def decode(path):
 encoded=path.read_bytes();assert len(encoded)<=32768 and hashlib.sha256(encoded[:-32]).digest()==encoded[-32:]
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
rules_by_kind={};decoded_count=0;views=0
for kind in ['starter','dense']:
 rules=json.loads((base/'inputs'/(kind+'.json')).read_text());rules_by_kind[kind]=rules
 unhashed=copy.deepcopy(rules);del unhashed['metadata']['hash']
 assert hashlib.sha256(json.dumps(unhashed,sort_keys=True,separators=(',',':'),ensure_ascii=False).encode()).hexdigest()==rules['metadata']['hash']
 for phase in ['lobby','active','terminal']:
  original=decode(base/'inputs'/f'{kind}-{phase}.match');decoded_count+=1;state_hash(original,rules)
  assert original['positions']==positions(rules) and all(p==0 for p in original['points'].values())
  count=len(original['positions']);assert original['tick']==({'lobby':0,'active':16,'terminal':rules['durationSteps']}[phase])
  assert original['revision']==count+(0 if phase=='lobby' else 1+original['tick'])
  for version in ['old','new','new25']:
   root=base/('trace-'+version)
   for suffix in ['restored','copy','source']+(['pending'] if phase=='active' else []):
    actual=decode(root/f'{kind}-{phase}-{suffix}.match');decoded_count+=1;state_hash(actual,rules)
    expected=copy.deepcopy(original)
    if suffix=='copy' and phase=='lobby':expected['started']=True;expected['revision']+=1
    if suffix=='pending':
     host_unit=next(unit for unit,player in original['seats'].items() if player==original['host'])
     expected['pending']={host_unit:0};expected['revision']+=1
    if suffix=='copy' and phase=='active':expected['tick']+=1;expected['revision']+=2;expected['stateHash']=actual['stateHash']
    assert actual==expected,(kind,phase,version,suffix)
    if suffix in ['restored','copy']:
     view=(root/f'{kind}-{phase}-{suffix}.view').read_text();views+=1
     assert f"tick={actual['tick']}," in view and f"stateHash={actual['stateHash']}" in view
runtime_results={}
if (base/'paper/result.json').exists():
 for kind in ['paper','folia']:
  raw=json.loads((base/kind/'result.json').read_text());rules=rules_by_kind['starter']
  expected={'lobby':(0,4,False,{}),'started':(0,5,True,{}),'before_partial_crash':(0,7,True,{'red:1':0,'red:2':0}),'committed_turn':(1,9,True,{}),'before_timeout_fault':(1,10,True,{'red:1':2}),'recovered_after_timeout_fault':(2,13,True,{})}
  assert set(raw['checkpoints'])==set(expected)
  for name,(tick,revision,started,pending) in expected.items():
   path=base/kind/'room-checkpoints'/(name+'.match');actual=decode(path);decoded_count+=1;state_hash(actual,rules)
   assert actual['id']==raw['room_id'] and actual['host']==raw['players'][0]
   assert actual['seats']==dict(zip(['red:1','red:2','blue:1','blue:2'],raw['players'][:4]))
   assert (actual['tick'],actual['revision'],actual['started'],actual['pending'])==(tick,revision,started,pending)
   wanted=positions(rules)
   if tick==2:wanted['red:1']=[1,0]
   assert actual['positions']==wanted and all(p==0 for p in actual['points'].values())
   recorded={key:value for key,value in actual.items() if key not in ['id','host','reference']}
   recorded['format']=2;recorded['file_sha256']=hashlib.sha256(path.read_bytes()).hexdigest()
   assert recorded==raw['checkpoints'][name]
  assert raw['timeout_write_failures']>=3
  runtime_results[kind]={'checkpoints':len(expected),'checks':len(raw['checks']),'final_tick':2,'final_revision':13,'timeout_failures':raw['timeout_write_failures']}
print(json.dumps({'passed':True,'independently_rehashed_checkpoints':decoded_count,'checked_views':views,'runtime':runtime_results},indent=2))
