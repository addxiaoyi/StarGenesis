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
import io,re,tarfile,xml.etree.ElementTree as ET,base64
base=Path(sys.argv[1]).resolve();inventory=json.loads((base/'inventory.json').read_text())
sha=lambda data:hashlib.sha256(data).hexdigest()
for name,record in inventory['files'].items():
 path=base/name;assert path.resolve().is_relative_to(base) and not path.is_symlink()
 data=path.read_bytes();assert record==dict(bytes=len(data),sha256=sha(data))
with tarfile.open(base/'payload.tar.gz') as archive:
 members=archive.getmembers();assert all(m.isfile() for m in members) and len(members)==len({m.name for m in members})
 payload={m.name:archive.extractfile(m).read() for m in members}
assert set(payload)==set(inventory['payload'])
for name,data in payload.items():assert inventory['payload'][name]==dict(bytes=len(data),sha256=sha(data)),name
def text(name):return payload[name].decode()
def obj(name):return json.loads(payload[name])
def counts(reports):return {key:sum(int(r.get(key,0)) for r in reports) for key in ['tests','failures','errors','skipped']}
secret_scan=obj('secret-scan.json')
assert secret_scan['distinct_temporary_credentials_checked']>0 and secret_scan['redacted_config_values']>=10
assert secret_scan['credential_matches']==secret_scan['private_key_files']==[]
for name,data in payload.items():
 assert not re.search(rb'-----BEGIN (?:RSA |EC |ENCRYPTED )?PRIVATE KEY-----',data),name
 if name.endswith('/plugins/StarGenesis/config.yml'):
  config=data.decode()
  for value in re.findall(r'(?m)^\s*(?:shared-secret|secret|password|forwarding-secret):\s*(.+)$',config):
   assert value=="'<redacted-test-secret>'",name
  relay=re.search(r'(?ms)^protocol-relay:\n(.*?)(?=^\S|\Z)',config)
  if relay:
   for value in re.findall(r'(?m)^ {4}[\w-]+:\s*(.+)$',relay[1]):assert value=="'<redacted-test-secret>'",name
for label in ['java21','java25']:
 with tarfile.open(fileobj=io.BytesIO(payload[label+'/reports.tar.gz'])) as archive:
  reports=[ET.fromstring(archive.extractfile(m).read()) for m in archive.getmembers()
           if m.isfile() and Path(m.name).name.startswith('TEST-') and m.name.endswith('.xml')]
 assert counts(reports)==dict(tests=1267,failures=0,errors=0,skipped=0) and len(reports)==126
 assert {**counts(reports),'suites':len(reports)}==obj(label+'/build.json')['junit']
 assert 'BUILD SUCCESS' in text(label+'/verify.log')
 assert obj(label+'/build.json')['plugin_sha256']==inventory['artifacts'][label]
 diff=obj('jar-diff.json')[label]
 assert diff['added']==['dev/stargenesis/paper/ArenaMatchService$1.class'] and diff['removed']==[]
 assert diff['changed']==['dev/stargenesis/paper/ArenaMatchService$Environment.class',
  'dev/stargenesis/paper/ArenaMatchService$PendingRoom.class','dev/stargenesis/paper/ArenaMatchService.class','dev/stargenesis/paper/StarGenesisPlugin.class']
 assert len(diff['nested_instructions_identical'])==2 and all(diff['nested_instructions_identical'].values())
 for nested in ['Environment','PendingRoom']:
  prefix=label+'/disassembly/'
  suffix='-dev.stargenesis.paper.ArenaMatchService$'+nested+'.txt'
  assert re.sub(r'#\d+','#',text(prefix+'baseline'+suffix))==re.sub(r'#\d+','#',text(prefix+'current'+suffix))
focused=[ET.fromstring(data) for name,data in payload.items() if name.startswith('focused-reports/TEST-')]
assert counts(focused)==dict(tests=70,failures=0,errors=0,skipped=0)
old=ET.fromstring(payload['baseline/test-reports/TEST-dev.stargenesis.paper.ArenaMatchWorkerTest.xml'])
assert counts([old])==dict(tests=2,failures=2,errors=0,skipped=0)
assert 'Ran 32 tests' in text('python-tests.log') and '\nOK\n' in text('python-tests.log')
assert text('boundaries.log').startswith('PASS:') and obj('syntax-command.json')['exit_code']==0
rules={}
for name,data in payload.items():
 if name.endswith('.json') and ('published-designs/' in name or name.endswith('/examples/arena_ruleset-v2.json')):
  rule=json.loads(data)
  if rule.get('kind')!='ARENA_RULESET':continue
  unhashed=copy.deepcopy(rule);del unhashed['metadata']['hash']
  digest=sha(json.dumps(unhashed,sort_keys=True,separators=(',',':'),ensure_ascii=False).encode())
  assert digest==rule['metadata']['hash']
  if digest in rules:assert rules[digest]==rule
  rules[digest]=rule
decoded={};replicated={}
for name,data in payload.items():
 if name.endswith('.match'):
  room=decode(data);state_hash(room,rules[room['reference'][2]]);decoded[name]=room
 if '/cluster-checkpoints/' in name and name.endswith('.bin'):
  assert sha(data[:-32])==data[-32:].hex()
  reader=Reader(data[:-32]);assert (reader.number('>i'),reader.number('>i'))==(0x53474152,1)
  room=decode(reader.take(reader.number('>i')))
  assert reader.number('>i')==1
  rule=json.loads(reader.take(reader.number('>i')));reader.end()
  unhashed=copy.deepcopy(rule);del unhashed['metadata']['hash']
  assert sha(json.dumps(unhashed,sort_keys=True,separators=(',',':'),ensure_ascii=False).encode())==rule['metadata']['hash']
  state_hash(room,rule);replicated[name]=room
runtime={};local_names=['paper','folia','recovery-paper','recovery-folia','lobby-paper','lobby-folia']
for label in local_names:
 raw=obj(label+'-result.json');prefix='runtime-'+label+'/'
 assert raw['passed'] and raw['lifecycle']=='completed' and not raw.get('error') and not raw.get('cleanup_error')
 expected=50 if label.startswith('recovery-') else 24 if label.startswith('lobby-') else 17
 assert len(raw['checks'])==expected and all(raw['checks'].values())
 assert raw['plugin_sha256']==inventory['artifacts']['java21']
 assert raw['script_sha256']==sha(payload['source/scripts/arena_match_recovery_smoke.mjs'])
 assert raw['server_log_sha256']==sha(payload[prefix+'server.log']) and raw['command_log_sha256']==sha(payload[prefix+'commands.log'])
 assert all(l['ready'] for l in raw['lifecycles'])
 normal=sum(l['exit_code']==0 and l['signal'] is None for l in raw['lifecycles'])
 crashes=sum(l['signal']=='SIGKILL' for l in raw['lifecycles'])
 assert (normal,crashes,len(raw['lifecycles']))==((1,3,4) if label.startswith('recovery-') else (2,0,2))
 assert obj(prefix+'final-room-files.json')==[] and obj(prefix+'ops.json')==[]
 assert 'allow-real-settlement: false' in text(prefix+'plugins/StarGenesis/config.yml')
 log=text(prefix+'server.log');assert 'Simulation state accessed outside its owner thread' not in log and 'Arena worker failed' not in log
 assert 'shutdown is incomplete' not in log
 for name,record in raw['checkpoints'].items():
  path=prefix+'room-checkpoints/'+name+'.match';actual=decoded[path]
  assert actual['id']==raw['room_id'] and actual['host']==raw['players'][0]
  recorded={key:value for key,value in actual.items() if key not in ['id','host','reference']}
  recorded.update(format=2,file_sha256=sha(payload[path]));assert recorded==record
 if label in ['paper','folia']:
  assert {name:r['revision'] for name,r in raw['checkpoints'].items()}==dict(created=0,first_join=1,after_expiry=2,after_shutdown=3,recovered=3)
  for tag,delay in [('slow',2000),('expiry',31500),('shutdown',2000)]:
   assert f'SGARENAWORKER HELD {tag} global=false thread=StarGenesis-arena-storage delay_ms={delay}' in log
   if tag!='shutdown':assert log.index('SGARENAWORKER HEARTBEAT '+tag)<log.index('SGARENAWORKER RELEASED '+tag)
  assert 'SGARENAWORKER REPLY shutdown' not in log
  assert log.index('SGARENAWORKER RELEASED shutdown')<log.index('StarGenesis stopped cleanly')
  assert 'SGARENAWORKER REPLY expiry-second global=true | 竞技请求在队列中已过期' in log
  expired=raw['checkpoints']['after_expiry'];stopped=raw['checkpoints']['after_shutdown']
  assert expired['seats']==dict(zip(['red:1','red:2'],raw['players'][:2]))
  assert stopped['seats']=={'blue:1':raw['players'][0],'red:2':raw['players'][1]}
  assert stopped['file_sha256']==raw['checkpoints']['recovered']['file_sha256']
  assert raw['worker_fixture']['sources']=={name:sha(payload['source/scripts/fixtures/arena-worker/'+name])
    for name in ['ArenaStorageGate.java','ArenaWorkerFixture.java','plugin.yml']}
 if label.startswith('recovery-'):
  assert raw['checkpoints']['recovered_after_timeout_fault']['revision']==13
  assert raw['checkpoints']['recovered_after_timeout_fault']['tick']==2 and raw['timeout_write_failures']>=3
 if label.startswith('lobby-'):
  assert len(raw['join_retries'])==6 and all(r['before']==r['after'] for r in raw['join_retries'])
  assert raw['checkpoints']['after_action_retry']['revision']==8
 runtime[label]=dict(checks=expected,normal_exits=normal,owned_crashes=crashes,checkpoints=len(raw['checkpoints']))
first=obj('baseline-paper-result.json');baseline=obj('baseline-final-paper-result.json')
assert first['lifecycle']==baseline['lifecycle']=='completed' and not first['passed'] and not baseline['passed']
assert not first['checks'] and 'Missing storage gate bytecode' in text('runtime-baseline-paper/server.log')
assert first['script_sha256']==sha(payload['first-fixture/arena_match_recovery_smoke.mjs'])
assert baseline['script_sha256']==sha(payload['source/scripts/arena_match_recovery_smoke.mjs'])
assert len(baseline['checks'])==5 and {k for k,v in baseline['checks'].items() if not v}=={'slow_storage_uses_worker','global_heartbeat_runs_during_slow_storage'}
assert 'client timed out after 30000 milliseconds' in baseline['error']
assert 'SGARENAWORKER HELD slow global=true' in text('runtime-baseline-final-paper/server.log')
assert 'SGARENAWORKER HELD expiry global=true' in text('runtime-baseline-final-paper/server.log')
for raw in [first,baseline]:
 assert not raw.get('cleanup_error') and len(raw['lifecycles'])==1 and raw['lifecycles'][0]['exit_code']==0
 assert raw['plugin_sha256']==inventory['baseline']['java21']
packets=0;pages=0;rosters=0
for mode in ['peer','cluster']:
 for kind in ['paper','folia']:
  label='peer-final-folia' if (mode,kind)==('peer','folia') else mode+'-'+kind
  raw=obj(label+'-result.json');prefix='runtime-'+label+'/'
  assert raw['passed'] and not raw.get('error') and all(raw['checks'].values())
  assert raw['plugin_jar_sha256']==inventory['artifacts']['java21']
  assert raw['benchmark_script_sha256']==sha(payload['source/scripts/protocol_proxy_smoke.mjs'])
  assert all(server['exit_code']==0 for server in raw['servers'].values())
  for server in list(raw['servers'].values())+raw['intentional_restarts']:
   assert server['log_sha256']==sha(payload[prefix+server['log_file']])
  for backend in ['hub_a','hub_b']:
   assert 'allow-real-settlement: false' in text(prefix+backend+'/plugins/StarGenesis/config.yml')
   assert obj(prefix+backend+'/ops.json')==[]
  expected_script='source/scripts/arena_cluster_runtime.mjs' if mode=='cluster' else (
   'source/scripts/arena_proxy_smoke_scenario.mjs' if label=='peer-final-folia' else 'pre-pacing/arena_proxy_smoke_scenario.mjs')
  assert raw['arena_scenario_sha256']==sha(payload[expected_script]),label
  if mode=='cluster':assert raw['etcd_harness_sha256']==sha(payload['source/scripts/arena_cluster_faults.py'])
  assert len(raw['checks'])==(37 if mode=='peer' else 30)
  if mode=='peer':
   query=raw['arena_query_views'];assert len(query['checkpoints'])==256 and len(query['pages'])==32
   ids=[str(uuid.UUID(int=10000+i)) for i in range(256)]
   for i,identity in enumerate(ids):
    path=prefix+'hub_b/plugins/StarGenesis/arena-matches/'+identity+'.match';actual=decoded[path]
    assert sha(payload[path])==query['checkpoints'][identity+'.match'] and actual['host']==str(uuid.UUID(int=20000+i))
    assert actual['revision']==(64 if i==255 else 0) and actual['tick']==0 and len(actual['seats'])==(64 if i==255 else 0)
   for index,page in enumerate(query['pages']):
    assert page['page']==index+1 and page['utf8_bytes']==len(page['text'].encode())<=4096
    assert re.findall(r'[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}',page['text'])==ids[index*8:(index+1)*8];pages+=1
   roster=raw['arena_roster']
   for view in roster['views']:
    path=prefix+'roster-checkpoints/'+view['name']+'.match';room=decoded[path];rosters+=1
    assert sha(payload[path])==roster['checkpoints'][view['name']]['sha256']
    assert view['utf8_bytes']==len(view['text'].encode())<=4096
    assert f"revision {room['revision']}" in view['text'] and room['id'] in view['text']
    slots=sorted(room['positions'])[(view['page']-1)*8:view['page']*8]
    rows=[]
    for slot in slots:
     occupant=room['seats'].get(slot);row=slot+' | '+(occupant if occupant else '空闲')
     if occupant==room['host']:row+=' | 房主'
     rows.append(row)
    assert view['text'].splitlines()[1:]==rows
  else:
   closed=raw['cluster_cleanup']['closed'];assert len(closed)==3 and all(member['exit_code']==-15 for member in closed)
   for member in closed:
    assert member['sha256']==sha(payload['runtime-'+label+'-etcd/'+Path(member['log']).name])
   expected={'pending':(0,6,{'red:2':2}),'successor':(0,6,{'red:2':2}),'completed-round':(1,9,{}),
     'ambiguous-commit':(1,10,{'red:1':0}),'rerouted-retry':(1,10,{'red:1':0}),'duplicate-replay':(1,10,{'red:1':0}),
     'before-crash':(1,10,{'red:1':0}),'after-crash':(1,10,{'red:1':0})}
   assert set(raw['cluster_checkpoints'])==set(expected)
   for name,record in raw['cluster_checkpoints'].items():
    path=prefix+record['file'];actual=replicated[path]
    assert record['bytes']==len(payload[path]) and record['sha256']==sha(payload[path])
    assert (actual['tick'],actual['revision'],actual['pending'])==expected[name] and actual['id']==raw['arena_room_id']
   assert payload[prefix+'cluster-checkpoints/pending.bin']==payload[prefix+'cluster-checkpoints/successor.bin']
   assert len({payload[prefix+'cluster-checkpoints/'+name+'.bin'] for name in list(expected)[3:]})==1
   for name in ['admission_join','admission_expiry','uncertain_request']:
    record=raw[name];encoded=base64.b64decode(record['original_packet'],validate=True)
    assert sha(encoded)==record['packet_sha256']
    reader=Reader(encoded[:-32]);assert (reader.number('>i'),reader.number('>i'),reader.number('>B'))==(0x53474143,3,0)
    source,target,authority=[reader.text() for _ in range(3)]
    identity,actor=reader.identity(),reader.identity();created,expires=reader.number('>q'),reader.number('>q')
    arguments=[reader.text() for _ in range(reader.number('>B'))];reader.end()
    assert source!=target and {source,target}=={'hub_a','hub_b'} and authority=='runtime_test' and expires-created==30000
    assert arguments=={'admission_join':['join',raw['arena_room_id'],'1','red:2'],
     'admission_expiry':['leave',raw['arena_room_id'],'4'],'uncertain_request':['act',raw['arena_room_id'],'1','wait']}[name]
    packets+=1
  runtime[label]=dict(checks=len(raw['checks']),backends_and_proxy_exited=True)
assert obj('peer-folia-command.json')['exit_code']==1 and 'peer-folia-result.json' not in payload
assert 'received=[\"请间隔一秒提交远程竞技命令。\"]' in text('peer-folia.log')
assert obj('peer-folia-orphans-observed.json')==[]
processes=obj('processes.json');assert processes['all_exited'] and not processes['live_recorded_pids']
assert all(c['exit_code']==0 for c in obj('build-commands.json'))
print(json.dumps(dict(passed=True,payload_files=len(payload),maven_tests_per_jdk=1267,focused_tests=70,new_worker_tests=9,
 python_tests=32,baseline_worker_test_failures=2,decoded_and_rehashed_local_checkpoints=len(decoded),
 decoded_and_rehashed_replicated_checkpoints=len(replicated),query_pages=pages,roster_views=rosters,
 decoded_cluster_packets=packets,independent_hmac_verification=False,runtime=runtime,
 temporary_credentials_absent=True,
 recorded_processes_exited=len(processes['pids'])),ensure_ascii=False,indent=2))
