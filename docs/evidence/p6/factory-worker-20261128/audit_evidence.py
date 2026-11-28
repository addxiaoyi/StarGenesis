"""Portable independent review of factory worker, receipt and real-server evidence."""
import base64,hashlib,importlib.util,io,json,re,struct,sys,tarfile,xml.etree.ElementTree as ET
from pathlib import Path
sys.dont_write_bytecode=True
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
 assert counts(reports)==dict(tests=1288,failures=0,errors=0,skipped=0) and len(reports)==128
 assert {**counts(reports),'suites':len(reports)}==obj(label+'/build.json')['junit']
 assert 'BUILD SUCCESS' in text(label+'/verify.log')
 assert obj(label+'/build.json')['plugin_sha256']==inventory['artifacts'][label]
 diff=obj('jar-diff.json')[label];assert diff['added']==diff['removed']==[]
 assert diff['changed']==['dev/stargenesis/paper/FactoryCommandRelayService$AuthenticatedPacket.class',
  'dev/stargenesis/paper/FactoryCommandRelayService.class','dev/stargenesis/paper/FactoryService$OnlineMember.class',
  'dev/stargenesis/paper/FactoryService$OrganizationView.class','dev/stargenesis/paper/FactoryService.class',
  'dev/stargenesis/paper/StarGenesisPlugin.class']
 assert len(diff['nested_instructions_identical'])==3 and all(diff['nested_instructions_identical'].values())
 for name in diff['nested_instructions_identical']:
  class_name=name[:-6].replace('/','.')
  values=[re.sub(r'#\d+','#',text(label+'/disassembly/'+version+'-'+class_name+'.txt')) for version in ['baseline','current']]
  assert values[0]==values[1]
focused=[ET.fromstring(data) for name,data in payload.items() if name.startswith('focused-reports/TEST-')]
# The focused folder retains only Factory suites from this invocation; stale reports are excluded at archive time.
assert counts(focused)==dict(tests=102,failures=0,errors=0,skipped=0),counts(focused)
old=ET.fromstring(payload['baseline/TEST-dev.stargenesis.paper.FactoryWorkerTest.xml'])
assert counts([old])==dict(tests=3,failures=2,errors=1,skipped=0)
first=ET.fromstring(payload['focused-first-reports/TEST-dev.stargenesis.paper.FactoryWorkerTest.xml'])
assert counts([first])==dict(tests=11,failures=1,errors=0,skipped=0)
assert len([r for r in focused if r.get('name','').endswith('FactoryWorkerTest')][0].findall('testcase'))==11
assert 'Ran 32 tests' in text('python-tests.log') and '\nOK\n' in text('python-tests.log')
assert text('boundaries.log').startswith('PASS:') and obj('syntax-command.json')['exit_code']==0
assert all(row['exit_code']==0 for row in obj('build-commands.json'))
assert obj('production-artifact-check.json')['fixture_classes_absent']
spec=importlib.util.spec_from_file_location('factory_review',base/'factory_review.py')
review=importlib.util.module_from_spec(spec);spec.loader.exec_module(review)
owner,peer=[review.offline(name) for name in ['SgFactoryOwner','SgFactoryPeer']]
extra=['00000000-0000-0000-0000-000000001234','00000000-0000-0000-0000-000000005678']
decoded={};record_counts=dict(factory=0,roster=0,receipts=0,transactions=0)
for name,data in payload.items():
 if not name.endswith('.checkpoint'):continue
 magic=struct.unpack('>I',data[:4])[0]
 if magic==0x53474643:
  decoded[name]=review.factory(data,None if 'runtime-proxy-' in name else [owner,peer]+extra);record_counts['factory']+=1
 elif magic==0x53474f52:decoded[name]=review.roster(data);record_counts['roster']+=1
 elif magic==0x53474649:decoded[name]=review.receipts(data);record_counts['receipts']+=1
 elif magic==0x53474654:record_counts['transactions']+=1
 else:raise AssertionError(name)
scan=obj('secret-scan.json');assert scan['distinct_temporary_credentials_checked']==2
assert scan['redacted_config_values']>=4 and scan['credential_matches']==scan['private_key_files']==[]
for name,data in payload.items():
 assert not re.search(rb'-----BEGIN (?:RSA |EC |ENCRYPTED )?PRIVATE KEY-----',data),name
 if name.endswith('/plugins/StarGenesis/config.yml'):
  config=data.decode();assert 'allow-real-settlement: false' in config
  relay=re.search(r'(?ms)^protocol-relay:\n(.*?)(?=^\S|\Z)',config)
  if relay:
   for value in re.findall(r'(?m)^ {4}[\w-]+:\s*(.+)$',relay[1]):assert value=="'<redacted-test-secret>'",name
runtime={}
expected_rosters={'initial':[owner],'after-initial-open':[owner],'close-committed':[owner,peer],
 'after-expired-old':[owner],'after-expired-current':[owner,peer],'write-denied':[owner],
 'write-retried':[owner,peer],'frozen':[owner,peer]+extra}
for label in ['paper','folia','menu-paper','menu-folia']:
 raw=obj(label+'-result.json');prefix='runtime-'+label+'/'
 assert raw['passed'] and raw['lifecycle']=='completed' and not raw.get('error') and not raw.get('cleanup_error'),label
 assert all(raw['checks'].values()) and raw['plugin_sha256']==inventory['artifacts']['java21']
 script='factory_menu_lifecycle_smoke.mjs' if label.startswith('menu-') else 'factory_worker_smoke.mjs'
 assert raw['script_sha256']==sha(payload['source/scripts/'+script])
 assert raw['server_log_sha256']==sha(payload[prefix+'server.log']) and raw['command_log_sha256']==sha(payload[prefix+'commands.log'])
 log=text(prefix+'server.log');assert 'shutdown is incomplete' not in log and 'Factory worker failed' not in log
 assert 'Simulation state accessed outside its owner thread' not in log and 'Could not pass event' not in log
 assert obj(prefix+'ops.json')==[]
 assert all(l['ready'] and l['exit_code']==0 and l['signal'] is None for l in raw['lifecycles'])
 assert len(raw['lifecycles'])==(1 if label.startswith('menu-') else 2)
 assert raw['owners']==[owner,peer]
 if label in ['paper','folia']:
  assert len(raw['checks'])==16 and raw['seeded_members']==extra
  ticks=dict(initial=0,after_slow=1,after_expiry=2,after_shutdown=3,recovered=3,after_restart_advance=4)
  assert set(raw['checkpoints'])==set(ticks)
  for name,tick in ticks.items():
   path=prefix+'checkpoints/'+name+'.checkpoint';actual=decoded[path]
   assert actual['tick']==tick and actual['actions']==actual['attempts']==actual['jobs']==0
   assert actual['sha256']==raw['checkpoints'][name]['sha256']
  for tag,delay in [('slow',2500),('expiry',31500),('shutdown',2500)]:
   assert f'SGFACTORYWORKER HELD {tag} global=false thread=StarGenesis-factory-storage delay_ms={delay}' in log
   if tag!='shutdown':assert log.index('SGFACTORYWORKER HEARTBEAT '+tag)<log.index('SGFACTORYWORKER RELEASED '+tag)
  assert 'SGFACTORYWORKER REPLY shutdown' not in log
  assert log.index('SGFACTORYWORKER RELEASED shutdown')<log.index('StarGenesis stopped cleanly')
  assert 'SGFACTORYWORKER REPLY expiry-second global=true | 工厂请求在队列中已过期' in log
  assert raw['checkpoints']['after_shutdown']==raw['checkpoints']['recovered']
  assert raw['fixture']['sources']=={name:sha(payload['source/scripts/fixtures/factory-worker/'+name]) for name in ['FactoryWorkerFixture.java','FactoryStorageGate.java','plugin.yml']}
  final=prefix+'plugins/StarGenesis/factory-v1.checkpoint'
  assert payload[final]==payload[prefix+'checkpoints/after_restart_advance.checkpoint']
  roster=decoded[prefix+'plugins/StarGenesis/factory-organization-v1.checkpoint'];assert roster['name']=='worker' and roster['owner']==owner
  assert sorted(roster['members'])==sorted([owner,peer]+extra)
 else:
  assert len(raw['checks'])==37 and raw['initial_open_checks'] and raw['offline_fixture_members']==extra
  assert 'captured=17 released=17' in log and 'SGFACTORYMENU ERROR' not in log
  for name,record in raw['checkpoints'].items():
   path=prefix+'checkpoints/'+name+'.checkpoint';actual=decoded[path]
   assert sha(payload[path])==record['sha256'] and actual['name']=='lifecycle' and actual['owner']==owner
   assert sorted(actual['members'])==sorted(expected_rosters[name])
  assert payload[prefix+'checkpoints/factory-created.checkpoint']==payload[prefix+'plugins/StarGenesis/factory-v1.checkpoint']
 runtime[label]=dict(checks=len(raw['checks']),normal_exits=len(raw['lifecycles']),owned_crashes=0)
local_packets=obj('local-packet-review.json');assert local_packets['temporary_keys_not_archived']
for kind in ['paper','folia']:
 label='proxy-'+kind;raw=obj(label+'-result.json');prefix='runtime-'+label+'/'
 assert raw['passed'] and not raw.get('error') and len(raw['checks'])==52 and all(raw['checks'].values())
 assert raw['plugin_jar_sha256']==inventory['artifacts']['java21']
 assert raw['benchmark_script_sha256']==sha(payload['source/scripts/protocol_proxy_smoke.mjs'])
 assert len(raw['intentional_restarts'])==3 and raw['intentional_restarts'][0]['signal']=='SIGKILL'
 assert all(r['exit_code']==0 and r['signal'] is None for r in raw['intentional_restarts'][1:])
 assert all(r['exit_code']==0 and r['signal'] is None for r in raw['servers'].values())
 for record in list(raw['servers'].values())+raw['intentional_restarts']:
  assert sha(payload[prefix+record['log_file']])==record['log_sha256']
 initial_log=text(prefix+raw['intentional_restarts'][0]['log_file'])
 assert 'SGFACTORY flood | firstPending 4 | totalPending 5 | rejected 1996 | completed 0' in initial_log
 assert 'SGFACTORY drained | pending 0 | completed 5' in initial_log
 for mark in ['RECEIVED','HEARTBEAT']:
  assert initial_log.index('SGFACTORYWORKER '+mark+' cached-retry')<initial_log.index('SGFACTORYWORKER RELEASED cached-retry')
 assert 'SGFACTORYWORKER HELD cached-retry global=false thread=StarGenesis-factory-storage delay_ms=5000' in initial_log
 for record in raw['intentional_restarts'][1:]:
  refused=text(prefix+record['log_file']);assert 'Cannot load virtual factory or relay checkpoints' in refused
  assert 'StarGenesis ready' not in refused
  # Diagnostic plugin also refuses to attach when its deliberately faulted dependency cannot enable.
  assert 'Cannot install bounded storage diagnostic' in refused
 final_path=prefix+'hub_b/plugins/StarGenesis/factory-v1.checkpoint';final=decoded[final_path]
 assert final['tick']==5 and final['jobs']==0 and final['actions']==2 and final['attempts']==6
 assert final['totals']=={'factory:component':104,'factory:ore':30,'factory:polymer':60,'factory:credit':1000}
 assert final['balances']['player:'+review.offline('SgRelaySource').replace('-','')]['factory:component']==28
 receipt_path=prefix+'hub_b/plugins/StarGenesis/factory-relay/inbox-v1.checkpoint';receipts=decoded[receipt_path]
 assert all(row['state']==1 and row['response'] for row in receipts.values())
 assert '已领取 2 个组件' in receipts[raw['factory_worker_replay']['request_id']]['response']
 for label2,records in raw['factory_path_snapshots'].items():
  for name,record in records.items():assert sha(payload[prefix+record['file']])==record['sha256']
 original=payload[prefix+raw['factory_path_snapshots']['paths-before']['factory']['file']]
 previous=decoded[prefix+raw['factory_path_snapshots']['paths-before']['receipts']['file']]
 for row in raw['factory_path_requests']:
  suffix='dangling' if row['dangling'] else 'readable'
  packet_bytes=base64.b64decode(row['packet_base64'],validate=True);assert sha(packet_bytes)==row['packet_sha256']
  packet=review.packet(packet_bytes);assert packet['id']==row['request_id']
  failed=raw['factory_path_snapshots']['receipt-'+suffix+'-failed']
  repaired=raw['factory_path_snapshots']['receipt-'+suffix+'-repaired']
  assert payload[prefix+failed['factory']['file']]==payload[prefix+repaired['factory']['file']]==original
  assert decoded[prefix+failed['receipts']['file']]==previous
  transaction=review.transaction(payload[prefix+failed['transaction']['file']],original,packet)
  updated=decoded[prefix+repaired['receipts']['file']]
  assert set(updated)==set(previous)|{packet['id']} and all(updated[k]==v for k,v in previous.items())
  assert updated[packet['id']]==dict(digest=packet['digest'],state=1,response=transaction['response'])
  assert receipts[packet['id']]==updated[packet['id']];previous=updated
 admission=raw['factory_target_admission'];assert admission['attempts']==2000 and admission['completed_after_drain']==5
 assert int(admission['next_retry_seen_nanos'])>int(admission['first_retry_seen_nanos'])
 assert admission['checkpoint_before']!=admission['checkpoint_after']
 for row,checked in zip(raw['factory_path_requests']+[admission],local_packets['packets'][kind],strict=True):
  data=base64.b64decode(row['packet_base64'],validate=True);packet=review.packet(data)
  assert checked['hmac_verified_locally'] and checked['packet_sha256']==sha(data)==row['packet_sha256']
  assert checked['request_id']==packet['id'] and checked['digest']==packet['digest']==receipts[packet['id']]['digest']
 manifest=obj(prefix+'factory-data-files.json')
 assert manifest['hub_a/plugins/StarGenesis']=={}
 assert set(manifest['hub_b/plugins/StarGenesis'])=={'factory-v1.checkpoint','factory-organization-v1.checkpoint','factory-relay/inbox-v1.checkpoint'}
 fault=raw['factory_inaccessible_relay'];prepared=raw['prepared_factory_transaction']
 for name in ['checkpoint','receipt','transaction','organization']:assert fault[name+'_before']==fault[name+'_after']
 assert fault['checkpoint_before']==prepared['before'] and fault['transaction_before']==prepared['transaction']
 runtime['proxy-'+kind]=dict(checks=len(raw['checks']),normal_exits=5,owned_crashes=1,completed_receipts=len(receipts))
old=obj('baseline-paper-result.json');prefix='runtime-baseline-paper/'
assert not old['passed'] and old['lifecycle']=='failed' and not old.get('cleanup_error')
assert old['checks']==dict(no_publication_before_commit=True,storage_uses_worker=False)
assert old['plugin_sha256']==inventory['baseline']['java21'] and len(old['lifecycles'])==1 and old['lifecycles'][0]['exit_code']==0
assert old['script_sha256']==sha(payload['source/scripts/factory_worker_smoke.mjs'])
log=text(prefix+'server.log');assert 'SGFACTORYWORKER HELD slow global=true' in log
assert log.index('SGFACTORYWORKER HEARTBEAT slow')>log.index('SGFACTORYWORKER RELEASED slow')
processes=obj('processes.json');assert processes['all_exited'] and not processes['live_recorded_pids']
result=dict(passed=True,base_commit=inventory['base_commit'],payload_files=len(payload),records_independently_decoded=record_counts,
 full_junit_tests_per_jdk=1288,focused_tests=102,new_concurrency_tests=11,python_tests=32,
 runtime=runtime,runtime_checks=sum(row['checks'] for row in runtime.values()),recorded_pids_exited=len(processes['pids']),
 temporary_packet_hmac_checks=sum(map(len,local_packets['packets'].values())),artifacts=inventory['artifacts'],
 limitations=['Shared Linux host and offline automated clients; no dedicated hardware or human acceptance.',
 'Synthetic storage delay verifies scheduler separation, not throughput or latency targets.',
 'Only factory owner ledger/roster/WAL/receipt work moved; source outbox and transport scheduling are outside this batch.',
 'Startup validation remains synchronous and rejects invalid storage.',
 'Two expected faulted startups per proxy run also prevent the diagnostic fixture from attaching.',
 'Public archive omits temporary credentials; HMAC checks are recorded locally, packet bodies and receipt bindings remain independently reviewable.',
 'Real settlement disabled; upstream StarCore atomic transfer and external completion gates remain open.'])
print(json.dumps(result,ensure_ascii=False,indent=2))
