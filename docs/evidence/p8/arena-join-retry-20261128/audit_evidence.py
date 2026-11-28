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
import io, re, tarfile, xml.etree.ElementTree as ET
base=Path(sys.argv[1]).resolve()
inventory=json.loads((base/'inventory.json').read_text())
sha=lambda data:hashlib.sha256(data).hexdigest()
for name,record in inventory['files'].items():
 path=base/name
 assert path.resolve().is_relative_to(base) and not path.is_symlink()
 data=path.read_bytes();assert len(data)==record['bytes'] and sha(data)==record['sha256']
with tarfile.open(base/'payload.tar.gz') as archive:
 members=archive.getmembers();assert all(m.isfile() for m in members)
 assert len(members)==len({m.name for m in members})
 payload={m.name:archive.extractfile(m).read() for m in members}
assert set(payload)==set(inventory['payload'])
for name,data in payload.items():
 expected=inventory['payload'][name]
 assert expected==dict(bytes=len(data),sha256=sha(data)),name
def text(name):return payload[name].decode()
def obj(name):return json.loads(payload[name])
def counts(reports):
 result={key:sum(int(r.get(key,0)) for r in reports) for key in ['tests','failures','errors','skipped']}
 result['suites']=len(reports);return result
for label in ['java21','java25']:
 with tarfile.open(fileobj=io.BytesIO(payload[label+'/reports.tar.gz'])) as archive:
  reports=[ET.fromstring(archive.extractfile(m).read()) for m in archive.getmembers()
           if m.isfile() and Path(m.name).name.startswith('TEST-') and m.name.endswith('.xml')]
 assert counts(reports)==obj(label+'/build.json')['junit']==dict(tests=1258,failures=0,errors=0,skipped=0,suites=125)
 assert 'BUILD SUCCESS' in text(label+'/verify.log')
 assert obj(label+'/build.json')['plugin_sha256']==inventory['artifacts'][label]
 assert obj('jar-diff.json')[label]==dict(added=[],removed=[],changed=['dev/stargenesis/paper/ArenaMatchService.class'],nested_instructions_identical={})
baseline_reports=[ET.fromstring(data) for name,data in payload.items() if name.startswith('baseline/test-reports/TEST-')]
assert counts(baseline_reports)==dict(tests=50,failures=2,errors=0,skipped=0,suites=3)
retry_report=next(r for r in baseline_reports if r.get('name').endswith('.ArenaJoinRetryTest'))
assert int(retry_report.get('tests'))==6 and int(retry_report.get('failures'))==2
for case in retry_report.findall('testcase'):
 for failed in case.findall('failure'):
  assert case.get('name').startswith('sameSeatRetrySucceedsWithoutStorageButChangingSeatsStillRequiresCommit')
  assert 'but was: <竞技房间未保存，旧状态仍有效：injected precommit sync failure>' in failed.get('message') or 'but was: <null>' in failed.get('message')
assert 'Ran 32 tests' in text('python-tests.log') and '\nOK\n' in text('python-tests.log')
assert text('boundaries.log').startswith('PASS:')
assert obj('syntax-command.json')['exit_code']==0
production='stargenesis-paper/src/main/java/dev/stargenesis/paper/'
old=text('baseline/ArenaMatchService.java')
before='        updated.join(player, slot);\n        persist(updated);'
after='        updated.join(player, slot);\n        if (updated.revision() != room.revision()) persist(updated);'
assert old.count(before)==1 and old.replace(before,after)==text('source/'+production+'ArenaMatchService.java')
assert payload['baseline/ArenaJoinRetryTest.java']==payload['source/stargenesis-paper/src/test/java/dev/stargenesis/paper/ArenaJoinRetryTest.java']
for name in ['ArenaRoom.java','ArenaRoomStore.java']:
 assert payload['baseline/'+name]==payload['source/'+production+name]
assert text('baseline/head.txt').strip()==inventory['base_commit']
rules=obj('source/stargenesis-design/src/main/resources/examples/arena_ruleset-v2.json')
unhashed=copy.deepcopy(rules);del unhashed['metadata']['hash']
assert sha(json.dumps(unhashed,sort_keys=True,separators=(',',':'),ensure_ascii=False).encode())==rules['metadata']['hash']
expected_revisions={'lobby':2,'after_normal_retries':2,'after_denied_move':2,'moved':3,'recovered':3,
                    'after_recovered_retry':3,'full_lobby':6,'started':7,'pending':8,'after_action_retry':8}
names=['SgMatchHost','SgMatchRed','SgMatchBlue','SgMatchPeer','SgMatchWatch']
players=[str(uuid.UUID(bytes=hashlib.md5(('OfflinePlayer:'+name).encode()).digest(),version=3)) for name in names]
failures={'host_same_seat_does_not_rewrite','member_same_seat_does_not_rewrite','host_same_seat_succeeds_when_writes_denied',
          'member_same_seat_succeeds_when_writes_denied','restored_same_seat_succeeds_when_writes_denied'}
normalized={};runs={};decoded_count=0
for label in ['baseline-paper','paper','folia']:
 raw=obj(label+'-result.json');prefix='runtime-'+label+'/'
 assert raw['lifecycle']=='completed' and not raw.get('error') and not raw.get('cleanup_error')
 assert len(raw['checks'])==24
 assert {key for key,value in raw['checks'].items() if not value}==(failures if label=='baseline-paper' else set())
 assert raw['passed']==(label!='baseline-paper')
 assert raw['plugin_sha256']==(inventory['baseline']['java21'] if label=='baseline-paper' else inventory['artifacts']['java21'])
 assert raw['script_sha256']==sha(payload['source/scripts/arena_match_recovery_smoke.mjs'])
 assert raw['server_log_sha256']==sha(payload[prefix+'server.log'])
 assert raw['command_log_sha256']==sha(payload[prefix+'commands.log'])
 assert len(raw['lifecycles'])==2 and all(l['ready'] and l['exit_code']==0 and l['signal'] is None for l in raw['lifecycles'])
 assert all(set(l['clients'])==set(names) for l in raw['lifecycles'])
 assert raw['players']==players
 assert 'allow-real-settlement: false' in text(prefix+'plugins/StarGenesis/config.yml')
 assert obj(prefix+'ops.json')==[] and obj(prefix+'final-room-files.json')==[]
 assert 'Could not pass event' not in text(prefix+'server.log') and 'Unhandled exception executing command' not in text(prefix+'server.log')
 assert set(raw['checkpoints'])==set(expected_revisions)
 states={}
 for name,revision in expected_revisions.items():
  encoded=payload[prefix+'room-checkpoints/'+name+'.match'];actual=decode(encoded);state_hash(actual,rules);decoded_count+=1
  assert actual['id']==raw['room_id'] and actual['host']==players[0]
  assert actual['revision']==revision and actual['tick']==0
  assert actual['started']==(name in ['started','pending','after_action_retry'])
  assert actual['pending']==({'red:1':0} if name in ['pending','after_action_retry'] else {})
  expected_seats={'red:1':players[0],'red:2':players[1]}
  if name in ['moved','recovered','after_recovered_retry']:
   del expected_seats['red:1'];expected_seats['blue:1']=players[0]
  if name in ['full_lobby','started','pending','after_action_retry']:
   expected_seats.update({'blue:1':players[2],'blue:2':players[3]})
  assert actual['seats']==expected_seats and actual['positions']==positions(rules) and all(p==0 for p in actual['points'].values())
  recorded={key:value for key,value in actual.items() if key not in ['id','host','reference']}
  recorded.update(format=2,file_sha256=sha(encoded));assert recorded==raw['checkpoints'][name]
  normalized.setdefault(name,[]).append({key:value for key,value in actual.items() if key!='id'})
  states[name]=sha(encoded)
 assert states['lobby']==states['after_normal_retries']==states['after_denied_move']
 assert states['moved']==states['recovered']==states['after_recovered_retry']
 assert states['pending']==states['after_action_retry']
 observations=raw['join_retries'];assert len(observations)==6
 rewrites=0
 for index,observation in enumerate(observations):
  before,after=observation['before'],observation['after'];name=observation['name']
  checkpoint='lobby' if index<4 else 'moved' if index==4 else 'pending'
  assert before['sha256']==after['sha256']==states[checkpoint]
  changed=before['metadata']!=after['metadata'];rewrites+=changed
  assert set(before['metadata'])==set(after['metadata'])=={'ino','size','mode','mtimeNs','ctimeNs'}
  assert changed==(label=='baseline-paper' and index<2)
  success='已加入竞技房间' if index<5 else '已提交本回合动作 1/4'
  accepted=success in observation['response']
  assert accepted==(label!='baseline-paper' or index<2 or index==5)
  assert raw['checks'][name]==(accepted and not changed)
  assert observation['response'] in text(prefix+'commands.log')
 runs[label]=dict(checks=24,failed=sorted(key for key,value in raw['checks'].items() if not value),
                  checkpoints=len(states),normal_join_rewrites=rewrites,normal_exits=2)
assert all(len(group)==3 and group[0]==group[1]==group[2] for group in normalized.values())
processes=obj('processes.json');assert processes['all_exited'] and not processes['live_recorded_pids']
for name in ['python-tests','boundaries','syntax','paper-runtime','folia-runtime']:
 assert obj(name+'-command.json')['exit_code']==0
for name in ['baseline-tests','baseline-paper-runtime']:
 assert obj(name+'-command.json')['exit_code']==1
assert all(record['exit_code']==0 for record in obj('build-commands.json'))
print(json.dumps(dict(passed=True,payload_files=len(payload),maven_tests_per_jdk=1258,python_tests=32,
                     baseline_test_failures=2,independently_rehashed_checkpoints=decoded_count,
                     normalized_checkpoint_triplets=len(normalized),state_hash=actual['stateHash'],
                     runtime=runs,recorded_processes_exited=len(processes['pids'])),ensure_ascii=False,indent=2))
