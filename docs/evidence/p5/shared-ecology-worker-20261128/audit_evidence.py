"""Portable independent audit of shared ecology worker, stored states and real-server evidence."""
import hashlib,importlib.util,io,json,re,struct,sys,tarfile,uuid,xml.etree.ElementTree as ET
from pathlib import Path
base=Path(sys.argv[1]).resolve()
sha=lambda data:hashlib.sha256(data).hexdigest()
inventory=json.loads((base/'inventory.json').read_text())
for name,record in inventory['files'].items():
 path=base/name;assert path.resolve().is_relative_to(base) and not path.is_symlink()
 data=path.read_bytes();assert record==dict(bytes=len(data),sha256=sha(data)),name
with tarfile.open(base/'payload.tar.gz') as archive:
 members=archive.getmembers();assert all(m.isfile() for m in members) and len(members)==len({m.name for m in members})
 payload={m.name:archive.extractfile(m).read() for m in members}
assert set(payload)==set(inventory['payload'])
for name,data in payload.items():assert inventory['payload'][name]==dict(bytes=len(data),sha256=sha(data)),name
def text(name):return payload[name].decode()
def obj(name):return json.loads(payload[name])
def counts(reports):return {key:sum(int(r.get(key,0)) for r in reports) for key in ['tests','failures','errors','skipped']}
for label in ['java21','java25']:
 with tarfile.open(fileobj=io.BytesIO(payload[label+'/reports.tar.gz'])) as archive:
  reports=[ET.fromstring(archive.extractfile(m).read()) for m in archive.getmembers()
   if m.isfile() and Path(m.name).name.startswith('TEST-') and m.name.endswith('.xml')]
 assert counts(reports)==dict(tests=1277,failures=0,errors=0,skipped=0) and len(reports)==127
 assert {**counts(reports),'suites':len(reports)}==obj(label+'/build.json')['junit']
 assert 'BUILD SUCCESS' in text(label+'/verify.log')
 assert obj(label+'/build.json')['plugin_sha256']==inventory['artifacts'][label]
 diff=obj('jar-diff.json')[label];assert diff['added']==diff['removed']==[]
 assert diff['changed']==['dev/stargenesis/paper/EcologyGroupStore$CommitUncertainException.class',
  'dev/stargenesis/paper/EcologyGroupStore$FileOperations.class','dev/stargenesis/paper/EcologyGroupStore.class',
  'dev/stargenesis/paper/SharedEcologyService$OnlineMember.class','dev/stargenesis/paper/SharedEcologyService$View.class',
  'dev/stargenesis/paper/SharedEcologyService.class','dev/stargenesis/paper/StarGenesisPlugin.class']
 assert len(diff['nested_instructions_identical'])==4 and all(diff['nested_instructions_identical'].values())
 for name in diff['nested_instructions_identical']:
  class_name=name[:-6].replace('/','.')
  values=[re.sub(r'#\d+','#',text(label+'/disassembly/'+version+'-'+class_name+'.txt')) for version in ['baseline','current']]
  assert values[0]==values[1]
focused=[ET.fromstring(data) for name,data in payload.items() if name.startswith('focused-reports/TEST-')]
assert counts(focused)==dict(tests=56,failures=0,errors=0,skipped=0)
old=ET.fromstring(payload['baseline/test-reports/TEST-dev.stargenesis.paper.SharedEcologyWorkerTest.xml'])
assert counts([old])==dict(tests=3,failures=2,errors=1,skipped=0)
assert len([r for r in focused if r.get('name','').endswith('SharedEcologyWorkerTest')][0].findall('testcase'))==10
assert 'Ran 32 tests' in text('python-tests.log') and '\nOK\n' in text('python-tests.log')
assert text('boundaries.log').startswith('PASS:') and obj('syntax-command.json')['exit_code']==0
spec=importlib.util.spec_from_file_location('ecology_review',base/'ecology_review.py')
review=importlib.util.module_from_spec(spec);spec.loader.exec_module(review)
def group(data):
 assert 73<=len(data)<=65792 and sha(data[:-32])==data[-32:].hex()
 reader=review.Reader(data[:-32]);assert (reader.number('>i'),reader.number('>i'))==(0x53474547,1)
 identity,owner=reader.identity(),reader.identity();count=reader.number('>B');assert 1<=count<=8
 members=[reader.identity() for _ in range(count)];assert members==sorted(set(members)) and owner in members
 size=reader.number('>i');assert 8<=size<=65536
 inner=reader.take(size);reader.end();state=review.ecology(inner)
 a,b=struct.unpack('>qq',uuid.UUID(identity).bytes)
 assert state['seed']==a^b and state['world_id']=='eco-shared-'+identity.replace('-','')
 assert state['conserved_matter']==227 and state['conserved_energy']==4+state['tick']*24 and state['energy_baseline']==4
 return dict(id=identity,owner=owner,members=members,state=state,file_sha256=sha(data),ecology_sha256=sha(inner))
decoded={name:group(data) for name,data in payload.items() if name.endswith('.eco')}
assert decoded
for name,data in payload.items():
 assert not re.search(rb'-----BEGIN (?:RSA |EC |ENCRYPTED )?PRIVATE KEY-----',data),name
 if name.endswith('/plugins/StarGenesis/config.yml'):
  config=data.decode();assert 'allow-real-settlement: false' in config
  relay=re.search(r'(?ms)^protocol-relay:\n(.*?)(?=^\S|\Z)',config)
  # Menu harness uses a minimal config; absent relay settings keep the production disabled default.
  if relay:assert 'enabled: false' in relay[1] and not re.search(r'(?m)^ {4}[\w-]+:',relay[1])
runtime={}
for label in ['paper','folia','recovery-paper','recovery-folia','menu-paper','menu-folia']:
 raw=obj(label+'-result.json');prefix='runtime-'+label+'/'
 assert raw['passed'] and raw['lifecycle']=='completed' and not raw.get('error') and not raw.get('cleanup_error'),label
 assert all(raw['checks'].values())
 assert raw['plugin_sha256']==inventory['artifacts']['java21']
 script='shared_menu_lifecycle_smoke.mjs' if label.startswith('menu-') else 'shared_ecology_recovery_smoke.mjs'
 assert raw['script_sha256']==sha(payload['source/scripts/'+script])
 assert raw['server_log_sha256']==sha(payload[prefix+'server.log']) and raw['command_log_sha256']==sha(payload[prefix+'commands.log'])
 log=text(prefix+'server.log');assert 'shutdown is incomplete' not in log and 'Shared ecology worker failed' not in log
 assert 'Simulation state accessed outside its owner thread' not in log and 'Could not pass event' not in log
 assert obj(prefix+'ops.json')==[]
 assert all(l['ready'] for l in raw['lifecycles'])
 normal=sum(l['exit_code']==0 and l['signal'] is None for l in raw['lifecycles'])
 crashes=sum(l['signal']=='SIGKILL' for l in raw['lifecycles'])
 assert (normal,crashes,len(raw['lifecycles']))==((1,4,5) if label.startswith('recovery-') else (1,0,1) if label.startswith('menu-') else (2,0,2))
 expected_owner=raw['owners'][0] if label.startswith('menu-') else raw['players'][0]
 for name,record in raw['checkpoints'].items():
  path=prefix+'checkpoints/'+name+'.eco';actual=decoded[path]
  assert actual['id']==raw['group_id'] and actual['owner']==expected_owner
  for key,value in record.items():
   if key in ['file_sha256','ecology_sha256','members']:assert actual[key]==value,(label,name,key)
   elif key in ['tick','state_hash']:assert actual['state'][key]==value,(label,name,key)
   elif key=='sha256':assert actual['file_sha256']==value,(label,name,key)
 if label in ['paper','folia']:
  assert len(raw['checks'])==19
  expected=dict(initial=0,first_step=1,after_expiry=2,after_shutdown=3,recovered=3)
  assert set(raw['checkpoints'])==set(expected)
  for name,tick in expected.items():
   actual=decoded[prefix+'checkpoints/'+name+'.eco'];assert actual['state']['tick']==tick and actual['members']==sorted(raw['players'][:2])
  for tag,delay in [('slow',2000),('expiry',31500),('shutdown',2000)]:
   assert f'SGSHAREDWORKER HELD {tag} global=false thread=StarGenesis-shared-ecology-storage delay_ms={delay}' in log
   if tag!='shutdown':
    for event in ['HEARTBEAT','AVAILABLE']:
     assert log.index('SGSHAREDWORKER '+event+' '+tag)<log.index('SGSHAREDWORKER RELEASED '+tag)
  assert 'SGSHAREDWORKER REPLY shutdown' not in log
  assert log.index('SGSHAREDWORKER RELEASED shutdown')<log.index('StarGenesis stopped cleanly')
  assert 'SGSHAREDWORKER REPLY expiry-second global=true | 共享生态请求在队列中已过期' in log
  assert raw['checkpoints']['after_shutdown']['file_sha256']==raw['checkpoints']['recovered']['file_sha256']
  assert raw['worker_fixture']['sources']=={name:sha(payload['source/scripts/fixtures/shared-worker/'+name]) for name in ['SharedWorkerFixture.java','EcologyStorageGate.java','plugin.yml']}
  assert obj(prefix+'final-group-files.json')==[]
 elif label.startswith('recovery-'):
  assert len(raw['checks'])==63
  assert raw['query_refresh'] and raw['requested_fault_seconds']==30 and not raw['storage_access_checks']
  assert raw['sustained_fault']['attempts']>=20 and raw['sustained_fault']['elapsed_seconds']+0.600>=30
  assert raw['sustained_fault']['failed_commits_logged']>=raw['sustained_fault']['attempts']
  ticks=dict(initial=0,first_menu_step=1,before_write_fault=2,recovered_step=3,before_response_reconciliation=4,response_reconciled=4,member_removed=4,final_steps=16)
  assert set(raw['checkpoints'])==set(ticks)
  for name,tick in ticks.items():
   actual=decoded[prefix+'checkpoints/'+name+'.eco'];assert actual['state']['tick']==tick
   assert actual['members']==sorted(raw['players'][:1 if name=='member_removed' else 2])
  assert 'SGECOLOGY flood | firstPending 4 | totalPending 5 | rejected 1996 | completed 0' in log
  assert 'SGECOLOGY drained | pending 0 | completed 5' in log
  assert raw['checkpoints']['response_reconciled']['file_sha256']==raw['checkpoints']['before_response_reconciliation']['file_sha256']
  assert obj(prefix+'final-group-files.json')==[]
 else:
  assert len(raw['checks'])==35 and 'captured=12 released=12' in log and 'SGSHAREDMENU ERROR' not in log
  assert len(re.findall(r'SGSHAREDMENU HELD [a-z-]+\n',log))==12
  for observation in raw['observations']:assert observation['after_count']==observation['before_count']
  expected={'created':0,'initial':0,'after-navigation':0,'command-close':1,'command-switch':2,'refresh-close':3,'write-failed':3,'write-retry':4,'member-removed':4,'final':5}
  for name,tick in expected.items():assert decoded[prefix+'checkpoints/'+name+'.eco']['state']['tick']==tick
  final=prefix+'plugins/StarGenesis/ecology-groups/'+raw['group_id']+'.eco'
  assert payload[final]==payload[prefix+'checkpoints/final.eco']
  assert obj(prefix+'final-group-files.json')==[raw['group_id']+'.eco']
 runtime[label]=dict(checks=len(raw['checks']),normal_exits=normal,owned_crashes=crashes,checkpoints=len(raw['checkpoints']))
old=obj('baseline-paper-result.json');prefix='runtime-baseline-paper/'
assert not old['passed'] and old['lifecycle']=='completed' and not old.get('cleanup_error')
assert len(old['checks'])==7 and {name for name,passed in old['checks'].items() if not passed}=={
 'slow_storage_uses_worker','global_heartbeat_during_storage','availability_probe_does_not_wait_for_storage'}
assert 'Timed out: member menu feedback during storage' in old['error']
assert old['plugin_sha256']==inventory['baseline']['java21']
assert old['script_sha256']==sha(payload['source/scripts/shared_ecology_recovery_smoke.mjs'])
assert len(old['lifecycles'])==1 and old['lifecycles'][0]['exit_code']==0
assert 'SGSHAREDWORKER HELD slow global=true' in text(prefix+'server.log')
assert 'SGSHAREDWORKER HELD expiry global=true' in text(prefix+'server.log')
processes=obj('processes.json');assert processes['all_exited'] and not processes['live_recorded_pids']
assert all(c['exit_code']==0 for c in obj('build-commands.json'))
print(json.dumps(dict(passed=True,payload_files=len(payload),maven_tests_per_jdk=1277,focused_tests=56,new_worker_tests=10,
 python_tests=32,baseline_test_failures=2,baseline_availability_timeout_errors=1,independently_rehashed_group_records=len(decoded),
 runtime=runtime,recorded_processes_exited=len(processes['pids'])),ensure_ascii=False,indent=2))
