"""Portable independent verification of factory source outbox scheduling and recovery evidence."""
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
expected_added=['FactoryCommandRelayService$1','FactoryRelayOutboxService$Forward','FactoryRelayOutboxService$Job',
 'FactoryRelayOutboxService$Transport','FactoryRelayOutboxService']
expected_changed=['FactoryCommandRelayService$AuthenticatedPacket','FactoryCommandRelayService','PeerCommandOutboxStore',
 'ProtocolNetworkService$MessageIdentity','ProtocolNetworkService','RelayStoragePaths','StarGenesisPlugin']
for label in ['java21','java25']:
 with tarfile.open(fileobj=io.BytesIO(payload[label+'/reports.tar.gz'])) as archive:
  reports=[ET.fromstring(archive.extractfile(m).read()) for m in archive.getmembers()
   if m.isfile() and Path(m.name).name.startswith('TEST-') and m.name.endswith('.xml')]
 assert counts(reports)==dict(tests=1303,failures=0,errors=0,skipped=0) and len(reports)==129
 assert {**counts(reports),'suites':len(reports)}==obj(label+'/build.json')['junit']
 tests=[r for r in reports if r.get('name','').endswith('FactoryRelayOutboxWorkerTest')]
 assert len(tests)==1 and len(tests[0].findall('testcase'))==15
 assert 'BUILD SUCCESS' in text(label+'/verify.log')
 assert obj(label+'/build.json')['plugin_sha256']==inventory['artifacts'][label]
 diff=obj('jar-diff.json')[label];assert diff['removed']==[]
 assert diff['added']==['dev/stargenesis/paper/'+name+'.class' for name in expected_added]
 assert diff['changed']==['dev/stargenesis/paper/'+name+'.class' for name in expected_changed]
 assert len(diff['nested_instructions_identical'])==2 and all(diff['nested_instructions_identical'].values())
 for name in diff['nested_instructions_identical']:
  class_name=name[:-6].replace('/','.')
  values=[re.sub(r'#\d+','#',text(label+'/disassembly/'+version+'-'+class_name+'.txt')) for version in ['baseline','current']]
  assert values[0]==values[1]
assert 'Tests run: 125, Failures: 0, Errors: 0, Skipped: 0' in text('focused-tests.log')
assert 'Ran 32 tests' in text('support-checks-corrected.log') and '\nOK\n' in text('support-checks-corrected.log')
assert 'PASS: public API' in text('support-checks-corrected.log')
assert obj('support-checks-corrected-command.json')['exit_code']==0
assert all(row['exit_code']==0 for row in obj('build-commands.json'))
assert obj('production-artifact-check.json')['fixture_classes_absent']
spec=importlib.util.spec_from_file_location('factory_review',base/'factory_review.py')
review=importlib.util.module_from_spec(spec);spec.loader.exec_module(review)
decoded={};record_counts=dict(factory=0,roster=0,receipts=0,transactions=0)
for name,data in payload.items():
 if not name.endswith('.checkpoint'):continue
 magic=struct.unpack('>I',data[:4])[0]
 if magic==0x53474643:decoded[name]=review.factory(data);record_counts['factory']+=1
 elif magic==0x53474f52:decoded[name]=review.roster(data);record_counts['roster']+=1
 elif magic==0x53474649:decoded[name]=review.receipts(data);record_counts['receipts']+=1
 elif magic==0x53474654:record_counts['transactions']+=1
 else:raise AssertionError(name)
scan=obj('secret-scan.json');assert scan['distinct_temporary_credentials_checked']==3
assert scan['redacted_config_values']>=6 and scan['credential_matches']==scan['private_key_files']==[]
for name,data in payload.items():
 assert not re.search(rb'-----BEGIN (?:RSA |EC |ENCRYPTED )?PRIVATE KEY-----',data),name
 if name.endswith('/plugins/StarGenesis/config.yml'):
  config=data.decode();assert 'allow-real-settlement: false' in config
  relay=re.search(r'(?ms)^protocol-relay:\n(.*?)(?=^\S|\Z)',config)
  if relay:
   for value in re.findall(r'(?m)^ {4}[\w-]+:\s*(.+)$',relay[1]):assert value=="'<redacted-test-secret>'",name
runtime={};local=obj('local-packet-review.json');assert local['temporary_keys_not_archived']
for kind in ['paper','folia']:
 label='proxy-'+kind;raw=obj(label+'-result.json');prefix='runtime-'+label+'/'
 assert raw['passed'] and not raw.get('error') and len(raw['checks'])==109 and all(raw['checks'].values())
 assert raw['plugin_jar_sha256']==inventory['artifacts']['java21']
 assert raw['benchmark_script_sha256']==sha(payload['source/scripts/protocol_proxy_smoke.mjs'])
 assert len(raw['intentional_restarts'])==3 and raw['intentional_restarts'][0]['signal']=='SIGKILL'
 assert all(r['exit_code']==0 and r['signal'] is None for r in raw['intentional_restarts'][1:])
 assert all(r['exit_code']==0 and r['signal'] is None for r in raw['servers'].values())
 source_restarts=raw['factory_source_restarts'];assert len(source_restarts)==1
 assert source_restarts[0]['exit_code']==0 and source_restarts[0]['signal'] is None
 for record in list(raw['servers'].values())+raw['intentional_restarts']+source_restarts:
  assert sha(payload[prefix+record['log_file']])==record['log_sha256']
 source_log=text(prefix+source_restarts[0]['log_file'])
 assert 'SGSUBMISSION flood | firstPending 4 | totalPending 5 | rejected 1996 | executed 0' in source_log
 assert 'SGSUBMISSION drained | pending 0 | executed 5' in source_log
 for tag,delay in [('save',3000),('scan',3000),('ack',3000),('expiry',31500),('offline',5000),('shutdown',3000)]:
  assert f'SGFACTORYOUTBOX HELD {tag} global=false thread=StarGenesis-factory-outbox delay_ms={delay}' in source_log
  if tag!='shutdown':assert source_log.index('SGFACTORYOUTBOX HEARTBEAT '+tag)<source_log.index('SGFACTORYOUTBOX RELEASED '+tag)
 assert 'SGFACTORYOUTBOX REPLY expiry-second global=true | 跨服请求排队已超过 30 秒，未创建发件箱记录' in source_log
 assert 'SGFACTORYOUTBOX REPLY shutdown' not in source_log
 assert source_log.index('SGFACTORYOUTBOX RELEASED shutdown')<source_log.index('StarGenesis stopped cleanly')
 assert 'shutdown is incomplete' not in source_log and 'Factory outbox worker failed' not in source_log
 initial_log=text(prefix+raw['intentional_restarts'][0]['log_file'])
 assert 'SGFACTORY flood | firstPending 4 | totalPending 5 | rejected 1996 | completed 0' in initial_log
 assert 'SGFACTORY drained | pending 0 | completed 5' in initial_log
 for mark in ['RECEIVED','HEARTBEAT']:
  assert initial_log.index('SGFACTORYWORKER '+mark+' cached-retry')<initial_log.index('SGFACTORYWORKER RELEASED cached-retry')
 assert 'SGFACTORYWORKER HELD cached-retry global=false thread=StarGenesis-factory-storage delay_ms=5000' in initial_log
 for record in raw['intentional_restarts'][1:]:
  refused=text(prefix+record['log_file']);assert 'Cannot load virtual factory or relay checkpoints' in refused
  assert 'StarGenesis ready' not in refused
 for backend in ['hub_a','hub_b']:assert obj(prefix+backend+'/ops.json')==[]
 final_path=prefix+'hub_b/plugins/StarGenesis/factory-v1.checkpoint';final=decoded[final_path]
 assert final['tick']==5 and final['jobs']==0 and final['actions']==2 and final['attempts']==6
 assert final['totals']=={'factory:component':104,'factory:ore':30,'factory:polymer':60,'factory:credit':1000}
 assert final['balances']['player:'+review.offline('SgRelaySource').replace('-','')]['factory:component']==28
 receipt_path=prefix+'hub_b/plugins/StarGenesis/factory-relay/inbox-v1.checkpoint';receipts=decoded[receipt_path]
 assert all(row['state']==1 and row['response'] for row in receipts.values())
 for label2,records in raw['factory_path_snapshots'].items():
  for name,record in records.items():assert sha(payload[prefix+record['file']])==record['sha256']
 original=payload[prefix+raw['factory_path_snapshots']['paths-before']['factory']['file']]
 previous=decoded[prefix+raw['factory_path_snapshots']['paths-before']['receipts']['file']]
 all_packets=[]
 for row in raw['factory_path_requests']:
  suffix='dangling' if row['dangling'] else 'readable'
  packet_bytes=base64.b64decode(row['packet_base64'],validate=True);assert sha(packet_bytes)==row['packet_sha256']
  all_packets.append(packet_bytes);packet=review.packet(packet_bytes);assert packet['id']==row['request_id']
  failed=raw['factory_path_snapshots']['receipt-'+suffix+'-failed'];repaired=raw['factory_path_snapshots']['receipt-'+suffix+'-repaired']
  assert payload[prefix+failed['factory']['file']]==payload[prefix+repaired['factory']['file']]==original
  assert decoded[prefix+failed['receipts']['file']]==previous
  transaction=review.transaction(payload[prefix+failed['transaction']['file']],original,packet)
  updated=decoded[prefix+repaired['receipts']['file']]
  assert set(updated)==set(previous)|{packet['id']} and all(updated[k]==v for k,v in previous.items())
  assert updated[packet['id']]==dict(digest=packet['digest'],state=1,response=transaction['response'])
  assert receipts[packet['id']]==updated[packet['id']];previous=updated
 admission=raw['factory_target_admission'];assert admission['attempts']==2000 and admission['completed_after_drain']==5
 assert int(admission['next_retry_seen_nanos'])>int(admission['first_retry_seen_nanos'])
 all_packets.append(base64.b64decode(admission['packet_base64'],validate=True))
 faults=raw['relay_outbox_paths']['faults'];assert len(faults)==9
 for row in faults:
  packet_bytes=base64.b64decode(row['packet'],validate=True);all_packets.append(packet_bytes)
  assert sha(packet_bytes)==row['packet_sha256'] and review.packet(packet_bytes)['id']==row['message_id']
  assert row['no_terminal_reply'] and row['response_read_rejected'] and row['dispatch_read_rejected']
  states=[payload[prefix+entry['file']] for entry in row['snapshots'].values()]
  assert len(states)==5 and len(set(states))==1
  for entry in row['snapshots'].values():assert sha(payload[prefix+entry['file']])==entry['sha256']
 worker=raw['factory_outbox_worker'];assert not worker['baseline'] and worker['queue_delay_ms']==31500
 assert all(item['storage_on_worker'] and item['heartbeat_before_release'] for item in worker['observations'])
 assert worker['before']['checkpoint']==worker['after']['checkpoint']==sha(payload[final_path])
 assert worker['after']['receipt']==sha(payload[receipt_path])
 for field in ['factory_outbox_worker','factory_outbox_shutdown_packet']:
  row=raw[field];data=base64.b64decode(row['packet_base64'],validate=True);all_packets.append(data)
  assert sha(data)==row.get('packet_sha256',row.get('sha256'))
  packet=review.packet(data)
  assert ('已领取 2 个组件' if field=='factory_outbox_worker' else '虚拟工厂 factory-main') in receipts[packet['id']]['response']
 for data,checked in zip(all_packets,local['packets'][label],strict=True):
  packet=review.packet(data)
  assert checked['hmac_verified_locally'] and checked['packet_sha256']==sha(data)
  assert checked['request_id']==packet['id'] and checked['digest']==packet['digest']==receipts[packet['id']]['digest']
 manifest=obj(prefix+'factory-data-files.json');assert manifest['hub_a/plugins/StarGenesis']=={}
 assert set(manifest['hub_b/plugins/StarGenesis'])=={'factory-v1.checkpoint','factory-organization-v1.checkpoint','factory-relay/inbox-v1.checkpoint'}
 runtime[label]=dict(checks=len(raw['checks']),normal_exits=6,owned_crashes=1,completed_receipts=len(receipts))
old=obj('baseline-retry-paper-result.json');prefix='runtime-baseline-retry-paper/'
assert not old['passed'] and not old.get('error')
assert len(old['checks'])==25 and sum(not value for value in old['checks'].values())==6
assert all(row['exit_code']==0 for row in old['servers'].values())
assert old['plugin_jar_sha256']==inventory['baseline']['java21']
assert old['benchmark_script_sha256']==sha(payload['baseline/scripts/protocol_proxy_smoke.mjs'])
log=text(prefix+old['servers']['hub_a']['log_file'])
for tag in ['save','scan','ack']:
 assert 'SGFACTORYOUTBOX HELD '+tag+' global=true' in log
 assert log.index('SGFACTORYOUTBOX HEARTBEAT '+tag)>log.index('SGFACTORYOUTBOX RELEASED '+tag)
row=old['factory_outbox_worker'];data=base64.b64decode(row['packet_base64'],validate=True);packet=review.packet(data)
receipts=decoded[prefix+'hub_b/plugins/StarGenesis/factory-relay/inbox-v1.checkpoint']
assert receipts[packet['id']]['digest']==packet['digest'] and sha(data)==local['packets']['baseline-retry-paper'][0]['packet_sha256']
assert local['packets']['baseline-retry-paper'][0]['hmac_verified_locally']
assert obj('baseline-paper-command.json')['exit_code']==1 and 'Required file does not exist:' in obj('baseline-paper-result.json')['error']
processes=obj('processes.json');assert processes['all_exited'] and not processes['live_recorded_pids']
result=dict(passed=True,base_commit=inventory['base_commit'],payload_files=len(payload),records_independently_decoded=record_counts,
 full_junit_tests_per_jdk=1303,focused_tests=125,new_concurrency_tests=15,python_tests=32,
 runtime=runtime,runtime_checks=sum(row['checks'] for row in runtime.values()),recorded_pids_exited=len(processes['pids']),
 temporary_packet_hmac_checks=sum(map(len,local['packets'].values())),artifacts=inventory['artifacts'],
 limitations=['Shared Linux host and automated offline clients; no dedicated hardware or human acceptance.',
 'Bounded synthetic delays verify scheduler isolation, not production throughput or latency.',
 'Source acknowledgement checks connectivity before deletion; disconnect or process failure during an admitted deletion can still lose player feedback.',
 'Protocol and arena source outbox threading are outside this change; startup checks remain synchronous.',
 'Temporary keys are omitted; HMAC verification is recorded locally while packet bodies and receipt bindings are independently decoded.',
 'Real settlement disabled; external acceptance and the published StarCore atomic transfer API remain open.'])
print(json.dumps(result,ensure_ascii=False,indent=2))
