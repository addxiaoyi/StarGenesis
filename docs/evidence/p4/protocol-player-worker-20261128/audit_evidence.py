"""Portable independent verification of personal protocol storage, scheduling and relay evidence."""
import base64,hashlib,importlib.util,io,json,re,sys,tarfile,xml.etree.ElementTree as ET
from pathlib import Path
sys.dont_write_bytecode=True
base=Path(sys.argv[1]).resolve();sha=lambda raw:hashlib.sha256(raw).hexdigest()
inventory=json.loads((base/'inventory.json').read_text())
for name,expected in inventory['files'].items():
 path=base/name;assert path.resolve().is_relative_to(base) and not path.is_symlink()
 raw=path.read_bytes();assert expected==dict(bytes=len(raw),sha256=sha(raw)),name
with tarfile.open(base/'payload.tar.gz') as archive:
 members=archive.getmembers();assert all(m.isfile() and '..' not in Path(m.name).parts for m in members)
 assert len({m.name for m in members})==len(members)
 payload={m.name:archive.extractfile(m).read() for m in members}
assert set(payload)==set(inventory['payload'])
for name,raw in payload.items():assert inventory['payload'][name]==dict(bytes=len(raw),sha256=sha(raw)),name
obj=lambda name:json.loads(payload[name]);text=lambda name:payload[name].decode()
for prefix,total,group in [('',1371,'initial_artifacts'),('final-',1374,'menu_artifacts'),('release-',1374,'feedback_artifacts'),('verified-',1375,'identity_artifacts'),('complete-',1376,'final_artifacts')]:
 for jdk in ['java21','java25']:
  label=prefix+jdk
  with tarfile.open(fileobj=io.BytesIO(payload[label+'/reports.tar.gz'])) as archive:
   suites=[ET.fromstring(archive.extractfile(m).read()) for m in archive.getmembers() if m.isfile() and Path(m.name).name.startswith('TEST-') and m.name.endswith('.xml')]
  counts={k:sum(int(s.get(k,0)) for s in suites) for k in ['tests','failures','errors','skipped']}
  assert len(suites)==(135 if prefix in ['verified-','complete-'] else 134) and counts==dict(tests=total,failures=0,errors=0,skipped=0),(label,counts)
  build=obj(label+'/build.json');assert build['junit']==dict(counts,suites=len(suites))
  assert build['plugin_sha256']==inventory[group][jdk]
assert 'Tests run: 61, Failures: 0, Errors: 0, Skipped: 0' in text('deadline-focused-2.log')
assert 'Ran 32 tests' in text('support.log') and '# tests 4\n' in text('support.log') and '# fail 0\n' in text('support.log')
regression=ET.fromstring(payload['pdc-reproduction/report.xml'])
assert (regression.get('tests'),regression.get('errors'),regression.get('failures'))==('10','1','0')
assert 'The found tag cannot store byte[]' in text('pdc-reproduction.log')
assert 'Compilation failure' in text('focused-new.log') and 'reference to receiveAsync is ambiguous' in text('deadline-focused.log')
for name in ['support','deadline-focused-2','builds','final-builds','release-builds','verified-builds','complete-builds']:assert obj(name+'-command.json')['exit_code']==0
for jdk in ['java21','java25']:
 diff=obj('incremental-jar-diff.json')['feedback'][jdk]
 assert not diff['added'] and not diff['removed']
 assert diff['changed']==['dev/stargenesis/paper/ProtocolNetworkService.class']
 assert obj('incremental-source-review.json')['feedback_only_expected_change']
 diff=obj('incremental-jar-diff.json')['identity'][jdk]
 assert not diff['added'] and not diff['removed']
 assert diff['changed']==['dev/stargenesis/paper/ProtocolNetworkService$MessageIdentity.class','dev/stargenesis/paper/ProtocolNetworkService.class']
 diff=obj('incremental-jar-diff.json')['pdc'][jdk]
 assert not diff['added'] and not diff['removed'] and diff['changed']==['dev/stargenesis/paper/PlayerStateStore$Snapshot.class','dev/stargenesis/paper/PlayerStateStore$UnavailableException.class','dev/stargenesis/paper/PlayerStateStore.class']
 for stage,names in [('identity',['ProtocolNetworkService$MessageIdentity']),('pdc',['PlayerStateStore$Snapshot','PlayerStateStore$UnavailableException'])]:
  for name in names:
   before=text('complete-'+jdk+'/disassembly/'+stage+'-before-'+name+'.txt')
   after=text('complete-'+jdk+'/disassembly/'+stage+'-after-'+name+'.txt')
   assert re.sub(r'#\d+','#',before)==re.sub(r'#\d+','#',after),(jdk,stage,name)
for path,raw in payload.items():
 if path.startswith('complete-source/stargenesis-paper/src/'):
  assert raw==payload['source/'+path.removeprefix('complete-source/')],path
spec=importlib.util.spec_from_file_location('review',base/'protocol_review.py');review=importlib.util.module_from_spec(spec);spec.loader.exec_module(review)
decoded={};invalid={}
for name,raw in payload.items():
 if not name.endswith('.state'):continue
 try:decoded[name]=review.checkpoint(raw)
 except AssertionError:
  # Known test samples must carry a valid outer envelope with a deliberately invalid inner checkpoint.
  owner,domain,fields=review.record(raw);inner=fields[domain+'-v1']
  assert name.endswith('-damaged.state') or Path(name).name in {'corrupt-inner-before.state','corrupt-inner-after.state','corrupt-before.state','corrupt-after.state'},name
  assert inner[:4]==bytes(4) or inner[4:8]==(999).to_bytes(4,'big') or inner[8:24].hex()!=owner.replace('-',''),name
  invalid[name]=dict(owner=owner,domain=domain)
runtime={};baseline_checks=0;initial_checks=0;fault_cases=0;verified_packets=0
local=obj('local-verification.json')
for name in sorted(payload):
 if not name.endswith('-result.json') or '/' in name:continue
 label=name.removesuffix('-result.json');r=obj(name);prefix='runtime-'+label+'/'
 fixture=r.get('fixture') if label.startswith('worker-') else r.get('protocol_player_fixture')
 if fixture:
  assert fixture['compile_exit']==fixture['archive_exit']==0
  for source,digest in fixture['sources'].items():assert sha(payload['source/scripts/fixtures/protocol-player-worker/'+source])==digest
 if 'admission_fixture' in r:
  for source,digest in r['admission_fixture']['sources'].items():assert sha(payload['source/scripts/fixtures/arena-input/'+source])==digest
 if label.startswith('worker-'):
  baseline=label=='worker-baseline-paper';initial=label.startswith('worker-fixed-')
  artifact=inventory['baseline' if baseline else 'initial_artifacts' if initial else 'menu_artifacts']['java21']
  assert r['plugin_sha256']==artifact and r['script_sha256']==sha(payload['source/scripts/protocol_player_worker_smoke.mjs'])
  assert r['lifecycle']=='completed' and not r.get('error') and len(r['checks'])==(20 if baseline else 40)
  failures=[key for key,value in r['checks'].items() if not value]
  assert len(failures)==(12 if baseline else 0)
  assert r['passed']==(not baseline)
  assert len(r['lifecycles'])==(1 if baseline else 2) and all(v['exit_code']==0 and v['signal'] is None for v in r['lifecycles'])
  assert r['server_log_sha256']==sha(payload[prefix+'server.log']) and r['command_log_sha256']==sha(payload[prefix+'commands.log'])
  state={key:decoded[prefix+'checkpoints/'+key+'.state'] for key in r['checkpoints']}
  for key,row in r['checkpoints'].items():assert sha(payload[prefix+'checkpoints/'+key+'.state'])==row['sha256']
  assert state['initial_chip']['equipped']=='genesis:protocol' and not state['after_reset']['unlocked']
  assert [v['payload'] for v in state['initial_inbox']['entries']]==['8:sequence=1:1'] and not state['after_clear']['entries']
  log=text(prefix+'server.log')
  for stage in ['chip-read','chip-write','inbox-read','inbox-write']+([] if baseline else ['new-view','latest-open','expiry']):
   release=log.index('SGPLAYERWORKER RELEASED '+stage)
   assert log.index('SGPLAYERWORKER HELD '+stage)<release
   for heartbeat in ['HEARTBEAT','ENTITY']:
    assert (log.index('SGPLAYERWORKER '+heartbeat+' '+stage)<release)==(not baseline)
  if baseline:baseline_checks=len(r['checks']);continue
  assert 'delay_ms=31500' in log and '超过 30 秒' in text(prefix+'commands.log')
  assert state['before_expiry']['entries'][0]['payload']=='8:sequence=1:2'
  assert not state['after_expiry_chip']['unlocked'] and not state['recovered_chip']['unlocked']
  stable=['before_expiry','after_expiry_inbox','after_disconnect','after_shutdown_inbox','recovered_inbox']
  assert len({sha(payload[prefix+'checkpoints/'+key+'.state']) for key in stable})==1
  assert not state['after_restart_clear']['entries']
  assert log.index('SGPLAYERWORKER RELEASED shutdown')<log.index('StarGenesis stopped cleanly',log.index('SGPLAYERWORKER HELD shutdown'))
  if initial:initial_checks+=len(r['checks']);continue
 elif label.startswith(('inbox-','chips-')):
  inbox=label.startswith('inbox-');script='protocol_inbox_interactions_smoke.mjs' if inbox else 'protocol_chip_menu_smoke.mjs'
  artifact=inventory['menu_artifacts']['java21'];assert r['plugin_sha256']==artifact
  assert r['script_sha256']==sha(payload['source/scripts/'+script]) and r['passed'] and not r.get('error')
  assert len(r['checks'])==(46 if inbox else 26) and all(r['checks'].values())
  assert len(r['lifecycles'])==(2 if inbox else 3) and sum(v['signal']=='SIGKILL' for v in r['lifecycles'])==1
  assert sum(v['exit_code']==0 for v in r['lifecycles'])==(1 if inbox else 2)
  for key,row in r['checkpoints'].items():
   file=prefix+'checkpoints/'+key+'.state';assert sha(payload[file])==row['sha256']
   state=decoded.get(file,invalid.get(file));assert state['owner']==row['owner'] and state['domain']==row['domain']
 else:
  assert label.startswith('proxy-');failed=label=='proxy-final-paper'
  artifact=inventory['menu_artifacts' if failed else 'feedback_artifacts' if label.startswith('proxy-release-') else 'final_artifacts']['java21'];assert r['plugin_jar_sha256']==artifact
  script=('pre-player-proxy' if failed else 'source')+'/scripts/protocol_proxy_smoke.mjs'
  assert r['benchmark_script_sha256']==sha(payload[script])
  for server in list(r['servers'].values())+r.get('intentional_restarts',[]):assert server['log_sha256']==sha(payload[prefix+server['log_file']])
  if failed:
   assert not r['passed'] and '排队过期或目标离线' in r['error'] and len(r['checks'])==22 and all(r['checks'].values())
   assert len(r['servers'])==3 and all(v['exit_code']==0 for v in r['servers'].values())
   continue
  assert r['passed'] and not r.get('error') and all(r['checks'].values())
  assert len(r['checks'])==78
  assert len(r['servers'])==3 and all(v['exit_code']==0 for v in r['servers'].values())
  assert len(r['intentional_restarts'])==1 and r['intentional_restarts'][0]['signal']=='SIGKILL'
  rows=r['protocol_checkpoint_faults']['cases'];assert len(rows)==4
  all_packets={v['message_id']:v for v in local[label]}
  for row in rows:
   fault_cases+=1;original=payload[prefix+row['snapshots']['original']['file']];damaged=payload[prefix+row['snapshots']['damaged']['file']]
   owner,domain,fields=review.record(original);other_owner,other_domain,other_fields=review.record(damaged)
   assert owner==other_owner==r['protocol_checkpoint_faults']['owner'] and domain==other_domain==row['domain']
   key=domain+'-v1';expected=bytearray(fields[key])
   if row['fault']=='version':expected[4:8]=(999).to_bytes(4,'big')
   else:expected[8]^=0xff
   assert other_fields[key]==expected
   assert not row['fixture_restored_lost_outbox'] and not any('目标服务器拒绝' in v or '已写入目标收件箱' in v for v in row['messages_during_fault'])
   raw=base64.b64decode(row['packet_base64'],validate=True);packet=review.packet(raw)
   assert dict(packet,hmac_verified=True)==all_packets[packet['message_id']];verified_packets+=1
   delivered=review.inbox(payload[prefix+row['snapshots']['delivered']['file']]);cleared=review.inbox(payload[prefix+row['snapshots']['cleared']['file']])
   assert len(delivered['entries'])==1 and not cleared['entries'] and delivered['receipts']==cleared['receipts']
   assert delivered['entries'][0]['session_id']==packet['message_id'] and delivered['entries'][0]['payload']==packet['payload']
   assert delivered['receipts'][packet['message_id']]==packet['expires']
  for row in r['protocol_player_relay_worker']['cases']:
   packet=review.packet(base64.b64decode(row['packet_base64'],validate=True));assert dict(packet,hmac_verified=True)==all_packets[packet['message_id']];verified_packets+=1
   saved={key:review.inbox(payload[prefix+record['file']]) for key,record in row['snapshots'].items()}
   for record in row['snapshots'].values():assert sha(payload[prefix+record['file']])==record['sha256']
   assert not saved['before']['entries'] and len(saved['committed']['entries'])==1 and not saved['cleared']['entries']
   assert saved['committed']['entries'][0]['payload']==packet['payload'] and saved['committed']['entries'][0]['session_id']==packet['message_id']
   assert saved['committed']['receipts']==saved['cleared']['receipts'] and saved['cleared']['receipts'][packet['message_id']]==packet['expires']
   log=text(prefix+r['servers']['hub_b']['log_file']);stage='relay-'+row['stage']
   assert f'SGPLAYERWORKER HELD {stage} global=false thread=StarGenesis-protocol-player-storage' in log
   for heartbeat in ['HEARTBEAT','ENTITY']:assert log.index('SGPLAYERWORKER '+heartbeat+' '+stage)<log.index('SGPLAYERWORKER RELEASED '+stage)
  task=r['protocol_task_admission']
  for row in task['floods']:assert row['attempts']==2000 and row['first_pending'] in [4,16] and row['rejected']==2000-row['first_pending']
  for label2,digest in task['checkpoints'].items():assert sha(payload[prefix+'protocol-task-checkpoints/'+label2+'.state'])==digest
  for row in task['packets']:
   packet=review.packet(base64.b64decode(row['encoded'],validate=True));assert dict(packet,hmac_verified=True)==all_packets[packet['message_id']];verified_packets+=1
  for backend in ['hub_a','hub_b']:
   assert obj(prefix+backend+'/ops.json')==[] and 'allow-real-settlement: false' in text(prefix+backend+'/plugins/StarGenesis/config.yml')
 if label.startswith('proxy-release-'):
  initial_checks+=len(r['checks']);continue
 runtime[label]=dict(checks=len(r['checks']),artifact=artifact)
assert set(runtime)=={'worker-final-paper','worker-final-folia','inbox-final-paper','inbox-final-folia','chips-final-paper','chips-final-folia','proxy-complete-paper','proxy-complete-folia'}
processes=obj('processes.json');assert processes['all_exited'] and not processes['live_recorded_pids']
scan=obj('secret-scan.json');assert not scan['credential_matches'] and not scan['private_key_files']
print(json.dumps(dict(passed=True,base_commit=inventory['base_commit'],payload_files=len(payload),full_junit_tests_per_jdk=1376,
 new_java_tests=30,focused_tests=61,python_tests=32,node_helper_tests=4,runtime=runtime,runtime_checks=sum(v['checks'] for v in runtime.values()),
 initial_runtime_checks=initial_checks,baseline_checks=baseline_checks,baseline_failed_checks=12,decoded_valid_player_records=len(decoded),
 validated_invalid_records=len(invalid),checkpoint_fault_cases=fault_cases,temporary_packet_hmac_checks=verified_packets,
 recorded_pids_exited=len(processes['pids']),final_artifacts=inventory['final_artifacts'],menu_artifacts=inventory['menu_artifacts'],goal_complete=False),ensure_ascii=False,indent=2))
