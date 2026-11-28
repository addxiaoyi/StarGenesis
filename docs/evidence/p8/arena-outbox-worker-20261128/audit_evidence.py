"""Portable source-outbox audit with independent packet and arena-state decoding."""
import base64
import copy
import hashlib
import importlib.util
import io
import json
from pathlib import Path
import re
import sys
import tarfile
import uuid
import xml.etree.ElementTree as ET

sys.dont_write_bytecode=True
base=Path(sys.argv[1]).resolve();sha=lambda raw:hashlib.sha256(raw).hexdigest()
inventory=json.loads((base/'inventory.json').read_text())
for name,expected in inventory['files'].items():
 file=base/name;assert file.resolve().is_relative_to(base) and not file.is_symlink()
 raw=file.read_bytes();assert expected==dict(bytes=len(raw),sha256=sha(raw)),name
with tarfile.open(base/'payload.tar.gz') as archive:
 members=archive.getmembers();assert all(member.isfile() for member in members)
 assert len(members)==len({member.name for member in members})
 payload={member.name:archive.extractfile(member).read() for member in members}
assert set(payload)==set(inventory['payload'])
for name,raw in payload.items():assert inventory['payload'][name]==dict(bytes=len(raw),sha256=sha(raw)),name
def obj(name):return json.loads(payload[name])
def text(name):return payload[name].decode()
def counts(suites):return {key:sum(int(suite.get(key,0)) for suite in suites) for key in ['tests','failures','errors','skipped']}
for jdk,total in [('java21',1339),('java25',1340)]:
 with tarfile.open(fileobj=io.BytesIO(payload[jdk+'/reports.tar.gz'])) as archive:
  suites=[ET.fromstring(archive.extractfile(member).read()) for member in archive.getmembers()
   if member.isfile() and Path(member.name).name.startswith('TEST-') and member.name.endswith('.xml')]
 assert counts(suites)==dict(tests=total,failures=0,errors=0,skipped=0) and len(suites)==131
 assert obj(jdk+'/build.json')['junit']==dict(counts(suites),suites=131)
 worker=[suite for suite in suites if suite.get('name','').endswith('ArenaRelayOutboxWorkerTest')]
 assert len(worker)==1 and len(worker[0].findall('testcase'))==total-1320
 assert obj(jdk+'/build.json')['plugin_sha256']==inventory['artifacts'][jdk]
 diff=obj('jar-diff.json')[jdk]
 assert not diff['removed'] and all(diff['nested_instructions_identical'].values())
 assert diff['changed']==['dev/stargenesis/paper/ArenaCommandRelayService$ReceiveWindow.class',
  'dev/stargenesis/paper/ArenaCommandRelayService$Route.class','dev/stargenesis/paper/ArenaCommandRelayService.class',
  'dev/stargenesis/paper/StarGenesisPlugin.class']
 assert all('Fixture' not in name for name in diff['added'])
focused=[ET.fromstring(raw) for name,raw in payload.items() if name.startswith('focused-final-reports/TEST-')]
assert counts(focused)==dict(tests=20,failures=0,errors=0,skipped=0)
assert 'Tests run: 128, Failures: 0, Errors: 0, Skipped: 0' in text('focused-second.log')
assert 'Ran 32 tests' in text('support-checks.log') and '\nOK\n' in text('support-checks.log')
assert '# tests 4\n' in text('proxy-helper-tests.log') and '# fail 0\n' in text('proxy-helper-tests.log')
assert obj('proxy-helper-tests-command.json')['exit_code']==0
spec=importlib.util.spec_from_file_location('review',base/'arena_review.py');review=importlib.util.module_from_spec(spec);spec.loader.exec_module(review)
rules={}
for name,raw in payload.items():
 if name.endswith('.json') and ('published-designs/' in name or name.endswith('/examples/arena_ruleset-v2.json')):
  rule=json.loads(raw)
  if rule.get('kind')!='ARENA_RULESET':continue
  unhashed=copy.deepcopy(rule);del unhashed['metadata']['hash']
  digest=sha(json.dumps(unhashed,sort_keys=True,separators=(',',':'),ensure_ascii=False).encode())
  assert digest==rule['metadata']['hash']
  if digest in rules:assert rules[digest]==rule
  rules[digest]=rule
decoded={};replicated={}
for name,raw in payload.items():
 if name.endswith('.match') or '/relay-path-snapshots/' in name and name.endswith('.checkpoint'):
  room=review.decode(raw);review.state_hash(room,rules[room['reference'][2]]);decoded[name]=room
 if '/cluster-checkpoints/' in name and name.endswith('.bin'):
  assert sha(raw[:-32])==raw[-32:].hex()
  reader=review.Reader(raw[:-32]);assert (reader.number('>i'),reader.number('>i'))==(0x53474152,1)
  room=review.decode(reader.take(reader.number('>i')));assert reader.number('>i')==1
  rule=json.loads(reader.take(reader.number('>i')));reader.end()
  unhashed=copy.deepcopy(rule);del unhashed['metadata']['hash']
  assert sha(json.dumps(unhashed,sort_keys=True,separators=(',',':'),ensure_ascii=False).encode())==rule['metadata']['hash']
  review.state_hash(room,rule);replicated[name]=room
local=obj('local-verification.json');runtime={};pages=0;rosters=0
for name in sorted(payload):
 if not name.endswith('-result.json') or '/' in name:continue
 label=name.removesuffix('-result.json');raw=obj(name);prefix='runtime-'+label+'/'
 old=label.startswith('baseline');broken=label in ['baseline-paper','baseline-corrected-paper','worker-paper']
 summary_bug=label=='worker-final-paper'
 assert raw['plugin_jar_sha256']==inventory['baseline' if old else 'artifacts']['java21']
 assert raw['benchmark_script_sha256'] in {sha(payload[key+'scripts/protocol_proxy_smoke.mjs']) for key in ['source/','pre-summary/']}
 records=list(raw['servers'].values())+raw.get('intentional_restarts',[])+raw.get('arena_source_restarts',[])
 for record in records:
  assert record['log_sha256']==sha(payload[prefix+record['log_file']])
  assert record['exit_code']==0 or record.get('signal')=='SIGKILL'
 for backend in ['hub_a','hub_b']:
  assert obj(prefix+backend+'/ops.json')==[]
  assert 'allow-real-settlement: false' in text(prefix+backend+'/plugins/StarGenesis/config.yml')
 if broken:
  assert not raw['passed'] and raw['error'].startswith('RangeError [ERR_OUT_OF_RANGE]') and len(raw['checks'])==15
 else:
  assert not raw.get('error')
  if old:assert label=='baseline-final-paper' and len(raw['checks'])==22 and not raw['passed']
  elif summary_bug:
   assert not raw['passed'] and obj('worker-paper-summary-review.json')==dict(original_passed=False,
    all_35_checks_passed=True,correct_scenario_lifecycle_passed=True,original_result_preserved=True)
  else:assert raw['passed']
 assert sum(not value for value in raw['checks'].values())==(8 if old and not broken else 6 if old else 0)
 packet_rows=[]
 if 'arena_outbox_worker' in raw:
  worker=raw['arena_outbox_worker'];states={}
  assert worker['baseline']==old
  logs='\n'.join(text(prefix+r['log_file']) for r in records if r.get('name')=='hub_a' or r in raw.get('arena_source_restarts',[]))
  for observation in worker['observations']:
   tag=observation['label'];assert observation['storage_on_worker']==observation['heartbeat_before_release']==(not old)
   assert ('SGARENAOUTBOX HELD '+tag+(' global=true' if old else ' global=false thread=StarGenesis-arena-outbox')) in logs
   assert (logs.index('SGARENAOUTBOX HEARTBEAT '+tag)<logs.index('SGARENAOUTBOX RELEASED '+tag))==(not old)
  for key,record in worker['snapshots'].items():
   data=payload[prefix+record['file']];assert sha(data)==record['sha256'];states[key]=data
   state=decoded[prefix+record['file']]
   assert state['id']==worker['room_id'] and state['revision']==0 and state['tick']==0 and not state['seats']
  assert len(set(states.values()))==1
  for row in worker['packets']:
   packet_rows.append(row['packet_base64']);packet=review.packet(base64.b64decode(row['packet_base64'],validate=True))
   assert packet['request_id']==row['request_id'] and packet['packet_sha256']==row['packet_sha256']
   assert packet['actor']==worker['actor'] and packet['arguments']==['rooms']
  if not old and not broken:
   assert len(raw['checks'])==35 and len(worker['observations'])==5
   assert [row['label'] for row in worker['packets']]==['save','ack','expired','expiry','shutdown']
   assert raw['intentional_restarts']==[] and len(raw['arena_source_restarts'])==1
   assert len(records)==4 and all(r['exit_code']==0 and not r.get('signal') for r in records)
   assert obj(prefix+'arena-data-files.json')['hub_a/plugins/StarGenesis']=={}
 if 'relay_outbox_paths' in raw:
  assert raw['relay_path_scenario_sha256']==sha(payload['source/scripts/relay_outbox_path_scenario.mjs'])
  assert len(raw['relay_outbox_paths']['faults'])==9
  for fault in raw['relay_outbox_paths']['faults']:
   packet_rows.append(fault['packet']);packet=review.packet(base64.b64decode(fault['packet'],validate=True))
   assert packet['request_id']==fault['message_id'] and packet['packet_sha256']==fault['packet_sha256']
   assert fault['no_terminal_reply'] and fault['dispatch_read_rejected'] and fault['response_read_rejected']
   values=[]
   for record in fault['snapshots'].values():
    data=payload[prefix+record['file']];assert sha(data)==record['sha256'];values.append(data)
   assert len(values)==5 and len(set(values))==1
 if label.startswith('peer-'):
  assert raw['arena_scenario_sha256']==sha(payload['source/scripts/arena_proxy_smoke_scenario.mjs'])
  assert len(raw['checks'])==74 and len(raw['intentional_restarts'])==4
  query=raw['arena_query_views'];identities=[str(uuid.UUID(int=10000+i)) for i in range(256)]
  assert len(query['checkpoints'])==256 and len(query['pages'])==32
  for i,identity in enumerate(identities):
   file=prefix+'hub_b/plugins/StarGenesis/arena-matches/'+identity+'.match';state=decoded[file]
   assert sha(payload[file])==query['checkpoints'][identity+'.match']
   assert state['revision']==(64 if i==255 else 0) and state['tick']==0
  for index,page in enumerate(query['pages']):
   assert page['page']==index+1 and page['utf8_bytes']==len(page['text'].encode())<=4096
   assert re.findall(r'[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}',page['text'])==identities[index*8:(index+1)*8];pages+=1
  roster=raw['arena_roster']
  for view in roster['views']:
   file=prefix+'roster-checkpoints/'+view['name']+'.match';state=decoded[file];rosters+=1
   assert sha(payload[file])==roster['checkpoints'][view['name']]['sha256']
   assert view['utf8_bytes']==len(view['text'].encode())<=4096
   assert f"revision {state['revision']}" in view['text'] and state['id'] in view['text']
   rows=[]
   for slot in sorted(state['positions'])[(view['page']-1)*8:view['page']*8]:
    actor=state['seats'].get(slot);row=slot+' | '+(actor if actor else '空闲')
    if actor==state['host']:row+=' | 房主'
    rows.append(row)
   assert view['text'].splitlines()[1:]==rows
 if label.startswith('cluster-'):
  assert len(raw['checks'])==41 and raw['arena_scenario_sha256']==sha(payload['source/scripts/arena_cluster_runtime.mjs'])
  assert raw['etcd_harness_sha256']==sha(payload['source/scripts/arena_cluster_faults.py'])
  assert raw['cluster_cleanup']['process_exit_code']==0 and len(raw['cluster_cleanup']['closed'])==3
  for record in raw['cluster_cleanup']['closed']:
   assert record['exit_code']==-15 and record['sha256']==sha(payload[prefix[:-1]+'-etcd/'+Path(record['log']).name])
  expected={'pending':(0,6,{'red:2':2}),'successor':(0,6,{'red:2':2}),'completed-round':(1,9,{}),
   'ambiguous-commit':(1,10,{'red:1':0}),'rerouted-retry':(1,10,{'red:1':0}),'duplicate-replay':(1,10,{'red:1':0}),
   'before-crash':(1,10,{'red:1':0}),'after-crash':(1,10,{'red:1':0})}
  assert set(raw['cluster_checkpoints'])==set(expected)
  for key,record in raw['cluster_checkpoints'].items():
   file=prefix+record['file'];state=replicated[file]
   assert record['bytes']==len(payload[file]) and record['sha256']==sha(payload[file])
   assert (state['tick'],state['revision'],state['pending'])==expected[key] and state['id']==raw['arena_room_id']
  assert len({payload[prefix+'cluster-checkpoints/'+key+'.bin'] for key in list(expected)[3:]})==1
  for key in ['admission_join','admission_expiry','uncertain_request']:
   record=raw[key];packet_rows.append(record['original_packet']);packet=review.packet(base64.b64decode(record['original_packet'],validate=True))
   assert packet['packet_sha256']==record['packet_sha256'] and packet['version']==3
   assert packet['arguments']=={'admission_join':['join',raw['arena_room_id'],'1','red:2'],
    'admission_expiry':['leave',raw['arena_room_id'],'4'],'uncertain_request':['act',raw['arena_room_id'],'1','wait']}[key]
 for encoded,verified in zip(dict.fromkeys(packet_rows),local['packets'][label],strict=True):
  assert verified==dict(review.packet(base64.b64decode(encoded,validate=True)),hmac_verified=True)
 if 'submission_admission' in raw:
  admission=raw['submission_admission']
  assert (admission['attempts'],admission['first_actor_pending'],admission['total_pending_with_other_actor'],
   admission['rejected'],admission['executed_after_drain'])==(2000,4,5,1996,5)
  assert admission['outboxes_before']==admission['outboxes_after']
 if not old and not broken:
  runtime[label]=dict(checks=len(raw['checks']),normal_exits=sum(r['exit_code']==0 for r in records),
   owned_crashes=sum(r.get('signal')=='SIGKILL' for r in records),summary_corrected_independently=summary_bug)
processes=obj('processes.json');assert processes['all_exited'] and not processes['live_recorded_pids']
print(json.dumps(dict(passed=True,base_commit=inventory['base_commit'],payload_files=len(payload),
 full_junit_tests=dict(java21=1339,java25=1340),focused_tests=128,final_concurrency_tests=20,python_tests=32,node_helper_tests=4,
 runtime=runtime,runtime_checks=sum(row['checks'] for row in runtime.values()),
 decoded_and_rehashed_local_checkpoints=len(decoded),decoded_and_rehashed_replicated_checkpoints=len(replicated),
 query_pages=pages,roster_views=rosters,temporary_packet_hmac_checks=sum(map(len,local['packets'].values())),
 recorded_pids_exited=len(processes['pids']),artifacts=inventory['artifacts'],goal_complete=False),ensure_ascii=False,indent=2))
