"""Portable independent verification of malformed-checkpoint retry evidence."""
import base64,hashlib,importlib.util,io,json,re,sys,tarfile,xml.etree.ElementTree as ET
from pathlib import Path
sys.dont_write_bytecode=True
base=Path(sys.argv[1]).resolve();sha=lambda raw:hashlib.sha256(raw).hexdigest()
inventory=json.loads((base/'inventory.json').read_text())
for name,expected in inventory['files'].items():
 path=base/name;assert path.resolve().is_relative_to(base) and not path.is_symlink()
 raw=path.read_bytes();assert expected==dict(bytes=len(raw),sha256=sha(raw)),name
with tarfile.open(base/'payload.tar.gz') as archive:
 members=archive.getmembers();assert all(m.isfile() for m in members) and len({m.name for m in members})==len(members)
 payload={m.name:archive.extractfile(m).read() for m in members}
assert set(payload)==set(inventory['payload'])
for name,raw in payload.items():assert inventory['payload'][name]==dict(bytes=len(raw),sha256=sha(raw)),name
obj=lambda name:json.loads(payload[name]);text=lambda name:payload[name].decode()
counts=lambda suites:{k:sum(int(s.get(k,0)) for s in suites) for k in ['tests','failures','errors','skipped']}
for label,total,suite_count,group in [('java21',1346,132,'runtime_artifacts'),('java25',1346,132,'runtime_artifacts'),
 ('final-java21',21,4,'final_artifacts'),('final-java25',21,4,'final_artifacts')]:
 with tarfile.open(fileobj=io.BytesIO(payload[label+'/reports.tar.gz'])) as archive:
  suites=[ET.fromstring(archive.extractfile(m).read()) for m in archive.getmembers()
          if m.isfile() and Path(m.name).name.startswith('TEST-') and m.name.endswith('.xml')]
 assert len(suites)==suite_count and counts(suites)==dict(tests=total,failures=0,errors=0,skipped=0)
 build=obj(label+'/build.json');assert build['junit']==dict(counts(suites),suites=suite_count)
 assert build['plugin_sha256']==inventory[group][label.removeprefix('final-')]
 selected=[s for s in suites if s.get('name','').endswith('ProtocolStoredCheckpointTest')]
 assert len(selected)==1 and len(selected[0].findall('testcase'))==6
assert 'Tests run: 12, Failures: 0, Errors: 0, Skipped: 0' in text('focused.log')
assert '# tests 4\n' in text('support.log') and '# fail 0\n' in text('support.log')
assert obj('support-command.json')['exit_code']==0
for label in ['java21','java25']:
 diff=obj('jar-diff.json')[label]
 assert not diff['added'] and not diff['removed'] and all(diff['nested_instructions_identical'].values())
 assert diff['changed']==['dev/stargenesis/paper/PlayerStateStore$UnavailableException.class',
  'dev/stargenesis/paper/PlayerStateStore.class','dev/stargenesis/paper/ProtocolInboxStore.class',
  'dev/stargenesis/paper/ProtocolMenu$ProtocolHolder.class','dev/stargenesis/paper/ProtocolMenu.class']
 diff=obj('final-jar-diff.json')[label]
 assert not diff['added'] and not diff['removed'] and all(diff['nested_instructions_identical'].values())
 assert diff['changed']==['dev/stargenesis/paper/PlayerStateStore$UnavailableException.class','dev/stargenesis/paper/PlayerStateStore.class']
 assert obj('diagnostic-disassembly-review.json')[label]['other_methods_identical']
spec=importlib.util.spec_from_file_location('review',base/'protocol_review.py');review=importlib.util.module_from_spec(spec);spec.loader.exec_module(review)
decoded={};damaged={};menu_damaged={}
for name,raw in payload.items():
 if not name.endswith('.state'):continue
 if name.endswith('-damaged.state'):damaged[name]=review.record(raw)
 elif Path(name).name in {'corrupt-inner-before.state','corrupt-inner-after.state','corrupt-before.state','corrupt-after.state'}:
  owner,domain,fields=review.record(raw);key=domain+'-v1';assert set(fields)=={key}
  encoded=fields[key];assert encoded[:4]==bytes(4)
  reference='equip-read-retry.state' if domain=='protocol-chips' else 'page-clamped.state'
  original=payload[str(Path(name).parent/reference)]
  original_owner,original_domain,original_fields=review.record(original)
  assert (owner,domain)==(original_owner,original_domain) and encoded[4:]==original_fields[key][4:]
  try:review.checkpoint(raw)
  except AssertionError:pass
  else:raise AssertionError('Invalid menu checkpoint was accepted')
  menu_damaged[name]=dict(owner=owner,domain=domain)
 else:decoded[name]=review.checkpoint(raw)
local=obj('local-verification.json');runtimes={};faults=0;packets=0
for name in sorted(payload):
 if not name.endswith('-result.json') or '/' in name:continue
 label=name.removesuffix('-result.json');raw=obj(name);prefix='runtime-'+label+'/'
 baseline=label=='baseline-paper';failed_menu=label=='inbox-paper'
 if 'protocol_checkpoint_faults' in raw:
  assert raw['plugin_jar_sha256']==inventory['baseline' if baseline else 'runtime_artifacts']['java21']
  assert raw['benchmark_script_sha256']==sha(payload['source/scripts/protocol_proxy_smoke.mjs'])
  assert raw['protocol_checkpoint_scenario_sha256']==sha(payload['source/scripts/protocol_checkpoint_faults_scenario.mjs'])
  assert not raw.get('error') and len(raw['checks'])==45
  assert sum(not v for v in raw['checks'].values())==(12 if baseline else 0)
  assert raw['passed']==(not baseline)
  records=list(raw['servers'].values())+raw['intentional_restarts']
  assert len(records)==4 and sum(r['exit_code']==0 for r in records)==3 and sum(r.get('signal')=='SIGKILL' for r in records)==1
  for r in records:assert r['log_sha256']==sha(payload[prefix+r['log_file']])
  for backend in ['hub_a','hub_b']:
   assert obj(prefix+backend+'/ops.json')==[]
   assert 'allow-real-settlement: false' in text(prefix+backend+'/plugins/StarGenesis/config.yml')
  scenario=raw['protocol_checkpoint_faults'];assert len(scenario['cases'])==4
  for index,(row,verified) in enumerate(zip(scenario['cases'],local[label],strict=True)):
   faults+=1;domain,fault=row['domain'],row['fault']
   assert (domain,fault)==[('protocol-chips','version'),('protocol-chips','owner'),('protocol-inbox','version'),('protocol-inbox','owner')][index]
   assert row['sequence']==80+index
   saved={}
   for tag,record in row['snapshots'].items():
    value=payload[prefix+record['file']];assert sha(value)==record['sha256'];saved[tag]=value
   first_owner,first_domain,first_fields=review.record(saved['original'])
   other_owner,other_domain,other_fields=review.record(saved['damaged'])
   assert first_owner==other_owner==scenario['owner'] and first_domain==other_domain==domain
   key=domain+'-v1';assert set(first_fields)==set(other_fields)=={key}
   original=first_fields[key];expected=bytearray(original)
   if fault=='version':expected[4:8]=(999).to_bytes(4,'big')
   else:expected[8]^=0xff
   assert other_fields[key]==expected and other_fields[key]!=original
   try:review.checkpoint(saved['damaged'])
   except AssertionError:pass
   else:raise AssertionError('Independent decoder accepted an invalid checkpoint')
   signed=base64.b64decode(row['packet_base64'],validate=True);packet=review.packet(signed);packets+=1
   assert dict(packet,hmac_verified=True)==verified
   assert packet['message_id']==row['request_id'] and packet['packet_sha256']==row['packet_sha256']
   assert packet['recipient']==scenario['owner'] and packet['payload']==f"8:sequence=2:{row['sequence']}"
   delivered=review.inbox(saved['delivered']);cleared=review.inbox(saved['cleared'])
   assert len(delivered['entries'])==1 and not cleared['entries'] and delivered['receipts']==cleared['receipts']
   entry=delivered['entries'][0]
   assert entry['session_id']==packet['message_id'] and entry['payload']==packet['payload']
   assert entry['sender']==packet['sender'] and entry['recipient']==packet['recipient']
   assert entry['sent_at']==packet['created'] and entry['expires_at']==packet['expires']
   assert delivered['receipts'][packet['message_id']]==packet['expires']
   assert row['fixture_restored_lost_outbox']==baseline
   terminal=[m for m in row['messages_during_fault'] if '目标服务器拒绝了跨服协议消息' in m or '跨服协议消息已写入目标收件箱' in m]
   if baseline:
    assert len(terminal)==1 and '目标服务器拒绝了跨服协议消息' in terminal[0]
    assert 'Rejected relayed protocol message for' in row['readable_failure_log']
   else:
    assert not terminal and row['readable_failure_log'].count('Cross-server protocol inbox rejected a message:')>=2
   for suffix in ['retains_original_outbox','sends_no_terminal_ack','repair_needs_no_outbox_intervention']:
    assert raw['checks'][domain+'-'+fault+'_'+suffix]==(not baseline)
  final=prefix+'hub_b/plugins/StarGenesis/player-state/'+scenario['owner']+'/protocol-inbox.state'
  assert payload[final]==saved['cleared']
 else:
  menu='inbox' if label.startswith('inbox') else 'chips'
  script='protocol_inbox_interactions_smoke.mjs' if menu=='inbox' else 'protocol_chip_menu_smoke.mjs'
  assert raw['script_sha256']==sha(payload['source/scripts/'+script])
  assert raw['plugin_sha256']==inventory['runtime_artifacts' if failed_menu else 'final_artifacts']['java21']
  assert obj(prefix+'ops.json')==[]
  assert 'allow-real-settlement: false' in text(prefix+'plugins/StarGenesis/config.yml')
  assert all(raw['checks'].values())
  if failed_menu:
   assert not raw['passed'] and raw['lifecycle']=='failed' and len(raw['checks'])==36
   assert 'Timeout Unsupported protocol inbox checkpoint format' in raw['error']
   assert len(raw['lifecycles'])==1 and raw['lifecycles'][0]['exit_code']==0
  else:
   assert raw['passed'] and not raw.get('error') and len(raw['checks'])==(46 if menu=='inbox' else 26)
   assert len(raw['lifecycles'])==(2 if menu=='inbox' else 3)
   assert sum(r.get('signal')=='SIGKILL' for r in raw['lifecycles'])==1
   assert sum(r['exit_code']==0 for r in raw['lifecycles'])==(1 if menu=='inbox' else 2)
  for key,record in raw['checkpoints'].items():
   file=prefix+'checkpoints/'+key+'.state';assert sha(payload[file])==record['sha256']
   state=decoded.get(file,menu_damaged.get(file));assert (state['owner'],state['domain'])==(record['owner'],record['domain'])
 if not baseline and not failed_menu:runtimes[label]=dict(checks=len(raw['checks']),artifact=raw.get('plugin_sha256',raw.get('plugin_jar_sha256')))
assert set(runtimes)=={'fixed-paper','fixed-folia','inbox-final-paper','inbox-final-folia','chips-final-paper','chips-final-folia'}
processes=obj('processes.json');assert processes['all_exited'] and not processes['live_recorded_pids']
scan=obj('secret-scan.json');assert not scan['credential_matches'] and not scan['private_key_files']
print(json.dumps(dict(passed=True,base_commit=inventory['base_commit'],payload_files=len(payload),full_junit_tests_per_jdk=1346,
 final_focused_tests_per_jdk=21,new_storage_tests=6,initial_focused_tests=12,node_helper_tests=4,runtime=runtimes,
 runtime_checks=sum(v['checks'] for v in runtimes.values()),decoded_valid_player_records=len(decoded),
 validated_invalid_records=len(damaged)+len(menu_damaged),checkpoint_fault_cases=faults,temporary_packet_hmac_checks=packets,
 recorded_pids_exited=len(processes['pids']),runtime_artifacts=inventory['runtime_artifacts'],final_artifacts=inventory['final_artifacts'],
 goal_complete=False),ensure_ascii=False,indent=2))
