"""Portable independent audit of blueprint transactions, bound assembly and recovery."""
import hashlib,io,json,sys,tarfile,xml.etree.ElementTree as ET
from pathlib import Path
sys.dont_write_bytecode=True
base=Path(sys.argv[1]).resolve();sys.path.insert(0,str(base))
import review_programs as programs
import review_replays as replay
import review_design as design
import review_editors as editors
import protocol_review as protocol
sha=lambda raw:hashlib.sha256(raw).hexdigest()
inventory=json.loads((base/'inventory.json').read_text())
for name,expected in inventory['files'].items():
 p=base/name;assert p.resolve().is_relative_to(base) and not p.is_symlink()
 raw=p.read_bytes();assert expected==dict(bytes=len(raw),sha256=sha(raw)),name
with tarfile.open(base/'payload.tar.gz') as archive:
 members=archive.getmembers();assert all(m.isfile() and not Path(m.name).is_absolute() and '..' not in Path(m.name).parts for m in members)
 assert len({m.name for m in members})==len(members)
 payload={m.name:archive.extractfile(m).read() for m in members}
assert set(payload)==set(inventory['payload'])
for name,raw in payload.items():assert inventory['payload'][name]==dict(bytes=len(raw),sha256=sha(raw)),name
obj=lambda name:json.loads(payload[name]);text=lambda name:payload[name].decode()
for jdk in ['java21','java25']:
 with tarfile.open(fileobj=io.BytesIO(payload[jdk+'/reports.tar.gz'])) as archive:
  suites=[ET.fromstring(archive.extractfile(m).read()) for m in archive.getmembers() if m.isfile() and Path(m.name).name.startswith('TEST-') and m.name.endswith('.xml')]
 totals={key:sum(int(s.get(key,0)) for s in suites) for key in ['tests','failures','errors','skipped']}
 assert totals==dict(tests=1428,failures=0,errors=0,skipped=0) and len(suites)==139
 assert obj(jdk+'/build.json')==dict(junit=dict(totals,suites=139),plugin_sha256=inventory['artifacts'][jdk])
 diff=obj('jar-diff.json')[jdk];assert not diff['removed']
 assert diff['added'] and all(n.startswith('dev/stargenesis/paper/BlueprintPlayerStore') for n in diff['added'])
 allowed=tuple('dev/stargenesis/paper/'+n for n in ['BlueprintEditorMenu','BlueprintAssemblyMenu','DesignCloneMenu','DesignExportMenu','StarGenesisPlugin'])
 assert all(n.startswith(allowed) for n in diff['changed'])
assert all(r['exit_code']==0 for r in obj('build-commands.json'))
assert obj('focused-01-command.json')['exit_code']==1 and 'local variables referenced from a lambda expression' in text('focused-01.log')
assert obj('focused-02-command.json')['exit_code']==0 and 'Tests run: 72, Failures: 0, Errors: 0, Skipped: 0' in text('focused-02.log')
assert 'Ran 32 tests' in text('support.log') and '# tests 4\n' in text('support.log') and '# fail 0\n' in text('support.log')
assert obj('support-command.json')['exit_code']==0 and obj('worker-script-syntax-command.json')['exit_code']==0
for p,h in obj('source-hashes.json').items():assert sha(payload['source/'+p])==h
stages=['open-read','place-write','preview-write','save-write','clone-read','clone-write','export-read','export-confirm-read','reset-write','assembly-read','assembly-write','assembly-reset']
counts=dict(blueprint=0,arena=0,program=0,program_hashes=0,assembly=0,protocol=0,invalid_saved=0,signed_packages=0,exports=0,final_files=0)
results={};records={};states={};finals={}

def decode(raw,label,key):
 owner,domain,fields=protocol.record(raw)
 if domain=='program':
  if key=='stale-fixture-program':
   previous=protocol.record(records[label]['pending-program'])[2]
   assert fields['program-editor-checkpoint-v1']==previous['program-editor-checkpoint-v1']
   assert fields['program-saved-v1']==previous['program-saved-v1'].replace(b'1.0.0',b'1.0.1',1)
   try:programs.read_record(raw,owner)
   except AssertionError:pass
   else:raise AssertionError('Corrupted fixture unexpectedly validated')
   counts['invalid_saved']+=1;return None
  value=programs.read_record(raw,owner);counts['program']+=1;counts['program_hashes']+=value['hashes_verified'];return value
 if domain=='laboratory':return replay.replay(raw,owner)
 if domain in ['blueprint','arena']:counts[domain]+=1;return editors.decode(fields,owner,domain)
 if domain=='assembly':
  counts['assembly']+=1;checkpoint=fields['blueprint-assembly-checkpoint-v1']
  assert sha(checkpoint[:-32])==checkpoint[-32:].hex()
  r=design.Reader(checkpoint[:-32]);assert (r.integer(),r.integer(),r.identity())==(0x53474131,1,owner)
  doc=design.document(r.text());count=r.integer();r.end();assert 0<=count<=len(doc['components'])
  assert doc['metadata']['author']==owner and doc['kind']=='BLUEPRINT'
  return dict(document=doc,count=count)
 assert domain=='protocol-chips',domain
 counts['protocol']+=1;return protocol.checkpoint(raw)

for name in sorted(payload):
 if '/' in name or not name.endswith('-result.json'):continue
 label=name.removesuffix('-result.json');result=obj(name);results[label]=result
 failed_fixture=label=='baseline-paper';failed_clone=label in ['clone-paper','clone-paced-paper'];failed_interactions=label=='interactions-folia';baseline=label.startswith('baseline');mode='baseline' if baseline else label.rsplit('-',1)[0].replace('-paced','').replace('-committed','');prefix='runtime-'+label+'/'
 assert result['plugin_sha256']==inventory['baseline' if baseline else 'artifacts']['java21']
 script={'baseline':'blueprint_player_worker_smoke.mjs','fixed':'blueprint_player_worker_smoke.mjs','assembly':'blueprint_assembly_smoke.mjs','clone':'design_clone_smoke.mjs','export':'design_export_smoke.mjs','interactions':'editor_interactions_smoke.mjs','checkpoints':'editor_checkpoints_smoke.mjs'}[mode]
 source='first-runtime-source/' if failed_fixture else 'first-clone-source/' if label=='clone-paper' else 'paced-clone-source/' if label=='clone-paced-paper' else 'first-interactions-source/' if label in ['interactions-paper','interactions-folia'] else 'source/'
 assert result['script_sha256']==sha(payload[source+'scripts/'+script]),label
 for file,key in [('server.log','server_log_sha256'),('commands.log','command_log_sha256')]:assert sha(payload[prefix+file])==result[key]
 assert obj(prefix+'ops.json')==[] and 'allow-real-settlement: false' in text(prefix+'plugins/StarGenesis/config.yml')
 assert not result.get('cleanup_error'),label
 failures=[key for key,value in result['checks'].items() if not value]
 if failed_fixture:
  assert result['lifecycle']=='failed' and 'Timeout hold save-write' in result['error']
  assert 'Connection range exceeded' in text(prefix+'commands.log')
 elif failed_clone:
  assert not result['passed'] and '1/2' in result['error'] and len(result['checks'])==32
  if label=='clone-paper':assert '存储请求过于频繁' in text(prefix+'commands.log')
  else:assert '存储请求过于频繁' not in text(prefix+'commands.log')
 elif failed_interactions:
  assert result['lifecycle']=='failed' and not result['passed'] and 'blueprint_move_retry_uses_the_same_coordinate' in result['error'] and len(result['checks'])==9
 elif baseline:
  assert result['lifecycle']=='completed' and not result.get('error') and not result['passed'] and len(result['checks'])==54
  assert set(failures)=={stage+'_'+check for stage in stages for check in ['storage_on_worker','global_heartbeat_before_release','player_heartbeat_before_release']}
 else:assert result['lifecycle']=='completed' and not result.get('error') and result['passed'] and not failures,label
 lives=result['lifecycles'];assert all(r['ready'] for r in lives)
 if mode in ['baseline','fixed']:
  assert len(lives)==(1 if baseline else 3) and all(r['exit_code']==0 and r['signal'] is None for r in lives)
  fixture=result['fixture'];assert fixture['compile_exit']==fixture['archive_exit']==0
  for file,digest in fixture['sources'].items():assert sha(payload[source+'scripts/fixtures/blueprint-player-worker/'+file])==digest
 elif failed_interactions:
  assert len(lives)==1 and lives[0]['exit_code']==0 and lives[0]['signal'] is None
 else:
  assert len(lives)==(3 if mode=='clone' and not failed_clone else 2) and all(r['signal']=='SIGKILL' for r in lives[:-1]) and lives[-1]['exit_code']==0,label
 records[label]={};states[label]={}
 for key,row in result['checkpoints'].items():
  raw=payload[prefix+'checkpoints/'+key+'.state'];assert sha(raw)==(row if isinstance(row,str) else row['sha256'])
  owner,domain,fields=protocol.record(raw)
  if isinstance(row,dict):assert (owner,domain)==(row['owner'],row['domain'])
  else:assert domain=='laboratory' and owner==result['owners'][0]
  records[label][key]=raw;states[label][key]=decode(raw,label,key)
 for file,raw in payload.items():
  if file.startswith(prefix+'fixtures/') and file.endswith('.sgdesign'):
   doc=design.package(raw,obj(prefix+'fixtures/publisher.json'));counts['signed_packages']+=1
   assert raw==payload[prefix+'plugins/StarGenesis/design-library/'+sha(raw)+'.sgdesign']
   sealed=file.removesuffix('.sgdesign')+'.json'
   if sealed in payload:assert doc==design.document(payload[sealed])
  if file.startswith(prefix+'exports/') and file.endswith('.sgdesign'):
   doc=design.package(raw,obj(prefix+'fixtures/owner-publisher.json'));counts['signed_packages']+=1
   assert raw==payload[prefix+'plugins/StarGenesis/design-library/'+sha(raw)+'.sgdesign']
   assert doc==design.document(payload[file.removesuffix('.sgdesign')+'.json'])
  if file.startswith(prefix+'plugins/StarGenesis/design-exports/') and file.endswith('.json'):
   doc=design.document(raw);counts['exports']+=1
   assert raw==json.dumps(doc,ensure_ascii=False,sort_keys=True,separators=(',',':')).encode()
   assert Path(file).name==doc['metadata']['author']+'-'+doc['kind'].lower()+'-'+doc['metadata']['hash']+'.json'
 finals[label]={}
 for file,raw in payload.items():
  if not file.startswith(prefix+'plugins/StarGenesis/player-state/') or not file.endswith('.state'):continue
  owner,domain,fields=protocol.record(raw);assert file==prefix+'plugins/StarGenesis/player-state/'+owner+'/'+domain+'.state'
  key=(owner,domain);assert key not in finals[label];finals[label][key]=raw;counts['final_files']+=1
  value=decode(raw,label,'final-'+domain)
  snapshots=[k for k,v in records[label].items() if protocol.record(v)[:2]==(owner,domain)]
  if failed_interactions and key==(result['owners'][0],'blueprint'):
   captured=states[label]['blueprint-moved'];actual=value['draft']['components'];before=captured['draft']['components']
   assert actual[:-1]==before and len(actual)==4
   assert (actual[-1]['id'],actual[-1]['x'],actual[-1]['y'],actual[-1]['z'])==('module_3',2,1,0)
   assert value['persisted']==captured['persisted'] and value['history'][0]==captured['draft']
  elif snapshots and not failed_fixture:assert raw==records[label][snapshots[-1]],(label,key,snapshots[-1])
 raw=records[label];values=states[label]
 if failed_clone:assert len(values['navigation-paged-draft']['draft']['components'])==({'clone-paper':37,'clone-paced-paper':33}[label])
 if failed_fixture or failed_clone or failed_interactions:continue
 # RELATIONS
 if mode=='clone':
  for domain in ['program','blueprint']:
   source_doc=design.document(payload[prefix+'fixtures/'+domain+'.json'])
   design.verify_clone(values['cloned-'+domain]['draft'],source_doc,result['owners'][0],domain)
   assert values['cloned-'+domain]['persisted']==values['initial-'+domain]['persisted']
   assert values['saved-'+domain]['draft']==values['saved-'+domain]['persisted']
  assert raw['cloned-program']==raw['recovered-program'] and raw['saved-blueprint']==raw['recovered-blueprint']
  assert raw['navigation-before-crash']==raw['navigation-recovered']
  assert values['navigation-assembly']['document']==values['navigation-saved']['persisted']
  assert values['navigation-assembly']['count']==len(values['navigation-assembly']['document']['components'])
  assert values['navigation-paged-draft']['persisted']==values['navigation-saved']['persisted']
  assert len(values['navigation-paged-draft']['draft']['components'])>45
 if mode=='export':
  for domain in ['program','blueprint']:
   original=values['saved-'+domain];pending=values['pending-'+domain]
   source_doc=design.document(payload[prefix+'fixtures/'+domain+'.json'])
   design.verify_clone(original['persisted'],source_doc,result['owners'][0],domain)
   assert pending['persisted']==original['persisted'] and pending['draft']!=original['persisted']
   assert raw['pending-'+domain]==raw['recovered-'+domain]
   for sharing in ['private','cloneable']:
    metadata=result['exports'][domain+'-'+sharing];exported=payload[prefix+'exports/'+domain+'-'+sharing+'.json']
    assert sha(exported)==metadata['sha256'] and exported==payload[prefix+'plugins/StarGenesis/design-exports/'+metadata['file']]
    doc=design.document(exported)
    assert {k:v for k,v in doc.items() if k!='metadata'}=={k:v for k,v in original['persisted'].items() if k!='metadata'}
    assert doc['metadata']['permissions']==dict(publicRead=sharing=='cloneable',allowClone=sharing=='cloneable',editors=[])
    for field in ['author','schemaVersion','source','dependencies']:assert doc['metadata'][field]==original['persisted']['metadata'][field]
   source_doc=design.document(payload[prefix+'exports/'+domain+'-cloneable.json'])
   design.verify_clone(values['peer-saved-'+domain]['persisted'],source_doc,result['owners'][1],domain)
   assert values['peer-cloned-'+domain]['persisted']==values['peer-initial-'+domain]['persisted']
 if mode=='assembly':
  assert raw['before-crash']==raw['recovered'] and raw['restarted']==raw['assembly-0']
  for name,count in [('placed-core',1),('completed',2),('new-blueprint-reset',0),('new-blueprint-completed',2)]:assert values[name]['count']==count
  assert values['new-blueprint-reset']['document']==values['blueprint-updated']['persisted']
  assert values['completed']['document']!=values['new-blueprint-reset']['document']
  assert all(row['before']==row['after'] for row in result['view_actions'])
 if mode=='interactions':
  assert all(row['before']==row['after'] for row in result['view_actions'])
  for domain in ['program','blueprint']:
   assert raw[domain+'-before-crash']==raw[domain+'-recovered']
   assert values[domain+'-saved']['draft']==values[domain+'-saved']['persisted']
   assert values[domain+'-saved-after-crash']['draft']==values[domain+'-saved-after-crash']['persisted']
  assert len(result['mutation_failures'])>=14
 if mode=='checkpoints':
  for domain in ['blueprint','arena']:
   assert raw[domain+'-before-crash']==raw[domain+'-recovered']
   assert len(values[domain+'-initial-0']['history'])>20
   assert len(protocol.record(raw[domain+'-initial-0'])[2][domain+'-editor-checkpoint-v1'])>1000000
   assert values[domain+'-final']['draft']==values[domain+'-final']['persisted']
 if mode in ['baseline','fixed']:
  log=text(prefix+'server.log')
  for stage in stages:
   release=log.index('SGBLUEPRINTWORKER RELEASED '+stage);assert log.index('SGBLUEPRINTWORKER HELD '+stage)<release
   for kind in ['HEARTBEAT','ENTITY']:assert (log.index('SGBLUEPRINTWORKER '+kind+' '+stage)<release)==(not baseline)
   if not baseline:assert 'SGBLUEPRINTWORKER HELD '+stage+' global=false thread=StarGenesis-blueprint-player-storage' in log
  assert raw['initial']==raw['after_read'] and raw['peer_initial']==raw['peer_final']
  assert raw['after_save']==raw['before_clone']
  assert raw['after_clone']==raw['before_export']==raw['after_export']
  assert values['initial']['persisted'] is None
  assert len(values['after_place']['draft']['components'])==2
  assert values['after_preview']['preview']==editors.shape(values['after_place']['draft'])
  assert values['after_save']['draft']==values['after_save']['persisted']
  assert values['after_clone']['persisted']==values['after_save']['persisted']
  source_doc=design.document(payload[prefix+'fixtures/blueprint.json'])
  design.verify_clone(values['after_clone']['draft'],source_doc,result['owners'][0],'blueprint')
  assert len(values['after_reset']['draft']['components'])==1 and values['after_reset']['persisted']==values['after_save']['persisted']
  assert raw['assembly_initial']==raw['assembly_after_read']==raw['assembly_after_reset']
  assert values['assembly_after_place']['count']==1
  assert values['assembly_after_place']['document']==values['after_save']['persisted']
  exports=[design.document(v) for p,v in payload.items() if p.startswith(prefix+'plugins/StarGenesis/design-exports/') and p.endswith('.json')]
  assert len(exports)==1 and exports[0]['components']==values['after_save']['persisted']['components'] and exports[0]['connections']==values['after_save']['persisted']['connections']
  if not baseline:
   assert raw['assembly_after_place']==raw['assembly_stale_refreshed']==raw['assembly_rejected_saved_change']
   assert values['assembly_rebound']==dict(count=0,document=values['new_saved']['persisted'])
   assert values['assembly_rebound']['document']!=values['assembly_after_place']['document']
   for key,rotation in [('closed_edit',0),('before_expiry',0),('after_expiry',1),('after_disconnect',2),('after_shutdown',3),('recovered',3),('after_restart_edit',0),('final_blueprint',0)]:
    components=values[key]['draft']['components'];assert len(components)==2
    assert next(c['rotation'] for c in components if c['id']=='module_1')==rotation
   assert raw['after_shutdown']==raw['recovered']
   assert 'delay_ms=31500' in log and '超过 30 秒' in text(prefix+'commands.log')
   assert log.index('SGBLUEPRINTWORKER RELEASED shutdown')<log.index('StarGenesis stopped cleanly',log.index('SGBLUEPRINTWORKER HELD shutdown'))
assert set(results)=={'baseline-paper','baseline-verified-paper','clone-paper','clone-paced-paper','interactions-paper','interactions-folia','interactions-committed-folia'}|{mode+'-'+kind for mode in ['fixed','assembly','clone-committed','export','checkpoints'] for kind in ['paper','folia']}
for left,right in [(mode+'-paper',mode+'-folia') for mode in ['fixed','assembly','clone-committed','export','checkpoints']]+[('interactions-paper','interactions-committed-folia')]:
 assert records[left]==records[right],(left,right)
 assert finals[left]==finals[right],(left,right)
for key,raw in records['baseline-verified-paper'].items():
 if key!='final_blueprint':assert records['fixed-paper'][key]==raw,key
processes=obj('processes.json');assert processes['all_exited'] and not processes['live_recorded_pids']
assert not obj('secret-scan.json')['private_key_files']
assert obj('target-artifact.json')['sha256']==inventory['artifacts']['java21']
print(json.dumps(dict(passed=True,base_commit=inventory['base_commit'],payload_files=len(payload),full_junit_tests_per_jdk=1428,junit_suites=139,new_java_tests=17,focused_tests=72,python_tests=32,node_helper_tests=4,
 runtime_checks=sum(len(r['checks']) for k,r in results.items() if not k.startswith('baseline') and k not in ['clone-paper','clone-paced-paper','interactions-folia']),checks_by_run={k:len(r['checks']) for k,r in results.items()},baseline_failed_checks=36,
 decoded=counts,recomputed_grid_hashes=replay.grid_hashes,independently_replayed_frames=replay.frames_verified,decoded_laboratory_records=replay.records,editor_decoding=editors.COUNTS,other_document_hashes=design.HASHES,
 recorded_pids_exited=len(processes['pids']),artifacts=inventory['artifacts'],goal_complete=False),ensure_ascii=False,indent=2))
