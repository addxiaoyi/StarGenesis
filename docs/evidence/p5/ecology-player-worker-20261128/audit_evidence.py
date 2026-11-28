"""Portable independent verification of personal ecology storage and worker regression evidence."""
import hashlib,io,json,re,sys,tarfile,xml.etree.ElementTree as ET
from pathlib import Path
sys.dont_write_bytecode=True
base=Path(sys.argv[1]).resolve();sys.path.insert(0,str(base))
import ecology_records as records
import protocol_review as protocol
sha=lambda raw:hashlib.sha256(raw).hexdigest()
inventory=json.loads((base/'inventory.json').read_text())
for name,expected in inventory['files'].items():
 path=base/name;assert path.resolve().is_relative_to(base) and not path.is_symlink()
 raw=path.read_bytes();assert expected=={'bytes':len(raw),'sha256':sha(raw)},name
with tarfile.open(base/'payload.tar.gz') as archive:
 members=archive.getmembers();assert all(m.isfile() and not Path(m.name).is_absolute() and '..' not in Path(m.name).parts for m in members)
 assert len({m.name for m in members})==len(members)
 payload={m.name:archive.extractfile(m).read() for m in members}
assert set(payload)==set(inventory['payload'])
for name,raw in payload.items():assert inventory['payload'][name]=={'bytes':len(raw),'sha256':sha(raw)},name
obj=lambda name:json.loads(payload[name]);text=lambda name:payload[name].decode()
for jdk in ['java21','java25']:
 with tarfile.open(fileobj=io.BytesIO(payload[jdk+'/reports.tar.gz'])) as archive:
  suites=[ET.fromstring(archive.extractfile(m).read()) for m in archive.getmembers() if m.isfile() and Path(m.name).name.startswith('TEST-') and m.name.endswith('.xml')]
 totals={key:sum(int(s.get(key,0)) for s in suites) for key in ['tests','failures','errors','skipped']}
 assert totals==dict(tests=1385,failures=0,errors=0,skipped=0) and len(suites)==136
 assert obj(jdk+'/build.json')=={'junit':dict(totals,suites=136),'plugin_sha256':inventory['artifacts'][jdk]}
 diff=obj('jar-diff.json')[jdk]
 assert all(name.startswith(('dev/stargenesis/paper/EcologyPlayerStore','dev/stargenesis/paper/PlayerStorageWorker')) for name in diff['added'])
 assert diff['removed']==['dev/stargenesis/paper/ProtocolStorageWorker$Job.class','dev/stargenesis/paper/ProtocolStorageWorker$Prepared.class','dev/stargenesis/paper/ProtocolStorageWorker.class']
 assert all(name.startswith(tuple('dev/stargenesis/paper/'+value for value in ['EcosystemMenu','EcologyRecipeMenu','PlayerStateStore','ProtocolPlayerStore','ProtocolMenu','ProtocolInboxMenu','StarGenesisPlugin'])) for name in diff['changed'])
assert all(row['exit_code']==0 for row in obj('build-commands.json'))
assert 'Tests run: 48, Failures: 0, Errors: 0, Skipped: 0' in text('focused.log')
assert 'Ran 32 tests' in text('support.log') and '# tests 4\n' in text('support.log') and '# fail 0\n' in text('support.log')
assert obj('corrected-script-syntax-command.json')['exit_code']==0
assert obj('corrected-v3-syntax-command.json')['exit_code']==0
protocol_records=0;decoded={};raw_records={};results={};final_records={};final_states={}
initial_stages=['open-read','step-write','gene-write','recipe-write','recipe-delete','return-read','reset-write']
runtime_checks=0
for name in sorted(payload):
 if '/' in name or not name.endswith('-result.json'):continue
 label=name.removesuffix('-result.json');result=obj(name);results[label]=result
 baseline=label=='baseline-paper';failed=label=='fixed-paper';second_failed=label=='fixed-v2-paper';is_protocol=label.startswith('protocol-');menus=label.startswith('menus-')
 prefix='runtime-'+label+'/'
 assert result['plugin_sha256']==inventory['baseline' if baseline else 'artifacts']['java21']
 source='first-worker-script/ecology_player_worker_smoke.mjs' if baseline or failed else 'source/scripts/'+('protocol_player_worker_smoke.mjs' if is_protocol else 'ecology_menu_storage_smoke.mjs' if menus else 'ecology_player_worker_smoke.mjs')
 if second_failed:source='second-worker-script/ecology_player_worker_smoke.mjs'
 assert result['script_sha256']==sha(payload[source])
 for file,key in [('server.log','server_log_sha256'),('commands.log','command_log_sha256')]:assert sha(payload[prefix+file])==result[key]
 assert obj(prefix+'ops.json')==[] and 'allow-real-settlement: false' in text(prefix+'plugins/StarGenesis/config.yml')
 if 'fixture' in result:
  fixture=result['fixture'];folder='protocol-player-worker' if is_protocol else 'ecology-player-worker'
  assert fixture['compile_exit']==fixture['archive_exit']==0
  for file,digest in fixture['sources'].items():assert sha(payload['source/scripts/fixtures/'+folder+'/'+file])==digest
 failures=[key for key,value in result['checks'].items() if not value]
 if baseline:
  assert result['lifecycle']=='completed' and not result['passed'] and not result.get('error')
  assert len(result['checks'])==34 and set(failures)=={stage+'_'+check for stage in initial_stages for check in ['storage_on_worker','global_heartbeat_before_release','player_heartbeat_before_release']}
 elif failed:
  assert result['lifecycle']=='failed' and not result['passed'] and len(result['checks'])==29 and not failures
  assert "Cannot read properties of undefined" in result['error']
 elif second_failed:
  assert result['lifecycle']=='failed' and not result['passed'] and len(result['checks'])==57
  assert failures==['restart_accepts_next_mutation'] and 'AssertionError' in result['error']
 else:
  assert result['lifecycle']=='completed' and result['passed'] and not result.get('error') and not failures
  assert len(result['checks'])==(40 if is_protocol else 39 if menus else 62),(label,len(result['checks']))
  runtime_checks+=len(result['checks'])
 lifecycles=result['lifecycles'];assert all(row['ready'] for row in lifecycles)
 if menus:assert len(lifecycles)==2 and lifecycles[0]['signal']=='SIGKILL' and lifecycles[1]['exit_code']==0
 else:assert len(lifecycles)==(1 if baseline or failed else 2 if is_protocol else 3) and all(row['exit_code']==0 and row['signal'] is None for row in lifecycles)
 decoded[label]={};raw_records[label]={}
 for key,row in result['checkpoints'].items():
  file=prefix+'checkpoints/'+key+'.state';raw=payload[file];assert sha(raw)==row['sha256']
  raw_records[label][key]=raw
  if row['domain']=='ecology':decoded[label][key]=records.player(raw,row['owner'],key)
  else:
   value=protocol.checkpoint(raw);assert value['owner']==row['owner'] and value['domain']==row['domain']
   decoded[label][key]=value;protocol_records+=1
 if not menus and not is_protocol:
  log=text(prefix+'server.log')
  for stage in initial_stages:
   release=log.index('SGECOWORKER RELEASED '+stage)
   assert log.index('SGECOWORKER HELD '+stage)<release
   for kind in ['HEARTBEAT','ENTITY']:assert (log.index('SGECOWORKER '+kind+' '+stage)<release)==(not baseline)
   if not baseline:assert 'SGECOWORKER HELD '+stage+' global=false thread=StarGenesis-ecology-player-storage' in log
  state=lambda key:decoded[label][key][1]['ecosystem-checkpoint-v4']
  raw=raw_records[label]
  assert raw['initial']==raw['after_read']==raw['after_reset']
  assert state('after_step')['tick']==1 and state('after_gene')['organisms'][0]['genome'][1]==2
  assert len(state('after_recipe')['reactions'])==1 and not state('after_delete')['reactions']
  assert raw['after_delete']==raw['after_gene']==raw['after_return']
  assert raw['peer_initial']==raw['peer_final'] if 'peer_final' in raw else True
  if not baseline and not failed:
   assert state('closed_step')['tick']==1 and len(state('switched_recipe')['reactions'])==1
   for key,tick in [('before_expiry',1),('after_expiry',2),('after_disconnect',3),('after_shutdown',4),('recovered',4),('after_restart_step',4 if second_failed else 5)]:
    assert state(key)['tick']==tick and len(state(key)['reactions'])==1,(label,key)
   assert raw['after_shutdown']==raw['recovered']
   assert 'delay_ms=31500' in log and '超过 30 秒' in text(prefix+'commands.log')
   assert log.index('SGECOWORKER RELEASED shutdown')<log.index('StarGenesis stopped cleanly',log.index('SGECOWORKER HELD shutdown'))
 elif menus:
  raw=raw_records[label];state=lambda key:decoded[label][key][1]['ecosystem-checkpoint-v4']
  for observation in result['observations']:assert observation['before']==observation['after']
  for failure in result['failures']:assert failure['before_view']==failure['after_view'] and any('无法保存或读取' in value for value in failure['messages'])
  assert raw['gene-write-denied']==raw['gene-bound'] and raw['step-write-denied']==raw['gene-retry']
  assert raw['recipe-add-denied']==raw['step-retry'] and raw['recipe-remove-denied']==raw['recipe-added']
  assert raw['recipe-removed']==raw['step-retry']
  for version in range(1,5):
   old,new=decoded[label][f'v{version}-input'],decoded[label][f'v{version}-migrated']
   key=f'ecosystem-checkpoint-v{version}'
   assert set(old[0])=={key} and set(new[0])=={key,'ecosystem-checkpoint-v4'}
   if version<4:assert old[0][key]==new[0][key]
   current=new[1]['ecosystem-checkpoint-v4']
   assert current['tick']==0 and current['population']==3 and current['conserved_matter']==131 and current['conserved_energy']==4
   assert len(current['species'])==5 and current['inventory']==current['initial_inventory']==[0]*5
  for a,b in [('current-priority-input','current-priority'),('corrupt-current-input','corrupt-current-after'),('before-crash','precrash-step-denied'),('before-crash','recovered')]:assert raw[a]==raw[b]
  assert state('final')['tick']==2 and not state('final')['reactions'] and state('final')['energy_input']==48
 elif is_protocol:
  raw=raw_records[label];state=decoded[label]
  assert state['initial_chip']['equipped']=='genesis:protocol' and not state['after_reset']['unlocked']
  assert len({sha(raw[key]) for key in ['before_expiry','after_expiry_inbox','after_disconnect','after_shutdown_inbox','recovered_inbox']})==1
  assert not state['after_restart_clear']['entries']
 final_records[label]={};final_states[label]={}
 for file,raw in payload.items():
  if not file.startswith(prefix+'plugins/StarGenesis/player-state/') or not file.endswith('.state'):continue
  owner,domain,fields=protocol.record(raw)
  assert file==prefix+'plugins/StarGenesis/player-state/'+owner+'/'+domain+'.state'
  key=(owner,domain);assert key not in final_records[label]
  final_records[label][key]=raw
  if domain=='ecology':
   value=records.player(raw,owner,'final-file')[1]['ecosystem-checkpoint-v4']
  else:
   value=protocol.checkpoint(raw);protocol_records+=1
  final_states[label][key]=value
  snapshots=[name for name,row in result['checkpoints'].items() if (row['owner'],row['domain'])==key]
  if second_failed and domain=='ecology' and owner==result['owners'][0]:
   assert value['tick']==5 and len(value['reactions'])==1
   assert value['state_hash']=='c2ec6b69dc8af4f009bbf7cc3b45fd3e80301515821ebbb56ab238958ce7691a'
   assert sha(raw)=='5cfe3a76d7e5b742b9a09ebe4bbfd0c1de9729bf53d556acafd4bd95d54606f7'
   assert raw!=raw_records[label][snapshots[-1]]
  elif snapshots:assert raw==raw_records[label][snapshots[-1]],(label,key,snapshots[-1])
  elif domain=='ecology':assert is_protocol and value['tick']==0
  elif is_protocol:assert domain=='protocol-chips' and value['equipped']=='genesis:protocol'
  else:assert domain=='protocol-chips' and not value['unlocked'] and not value['equipped']
 assert len(final_records[label])==4,(label,len(final_records[label]))
assert raw_records['menus-paper']==raw_records['menus-folia']
assert raw_records['fixed-v3-paper']==raw_records['fixed-v3-folia']
for label in ['baseline-paper','fixed-paper','fixed-v2-paper']:
 for key,raw in raw_records[label].items():
  if label=='fixed-v2-paper' and key=='after_restart_step':continue
  assert raw==raw_records['fixed-v3-paper'][key],(label,key)
assert final_records['fixed-v2-paper']==final_records['fixed-v3-paper']==final_records['fixed-v3-folia']
assert set(results)=={'baseline-paper','fixed-paper','fixed-v2-paper','fixed-v3-paper','fixed-v3-folia','menus-paper','menus-folia','protocol-paper','protocol-folia'}
assert runtime_checks==282
target=obj('target-artifact.json');assert target['sha256']==inventory['artifacts']['java21']
processes=obj('processes.json');assert processes['all_exited'] and not processes['live_recorded_pids']
assert not obj('secret-scan.json')['private_key_files']
print(json.dumps(dict(passed=True,base_commit=inventory['base_commit'],payload_files=len(payload),full_junit_tests_per_jdk=1385,new_java_tests=9,focused_tests=48,python_tests=32,node_helper_tests=4,
 runtime_checks=runtime_checks,worker_checks_per_server=62,menu_checks_per_server=39,protocol_checks_per_server=40,baseline_checks=34,baseline_failed_checks=21,first_script_checks_before_error=29,
 second_script_checks=57,second_script_failed_checks=['restart_accepts_next_mutation'],second_script_captured_tick=4,second_script_actual_final_tick=5,
 decoded_ecology_records=records.records,rehashed_current_checkpoints=records.current_states,rehashed_legacy_checkpoints=records.old_states,validated_invalid_inner_fields=records.intentionally_invalid,
 decoded_protocol_records=protocol_records,final_player_files=sum(len(value) for value in final_records.values()),recorded_pids_exited=len(processes['pids']),artifacts=inventory['artifacts'],goal_complete=False),ensure_ascii=False,indent=2))
