"""Portable audit of program transaction ordering, immutable state and runtime recovery."""
import hashlib,io,json,sys,tarfile,xml.etree.ElementTree as ET
from pathlib import Path
sys.dont_write_bytecode=True
base=Path(sys.argv[1]).resolve();sys.path.insert(0,str(base))
import review_programs as programs
import review_replays as replay
import review_design as design
import protocol_review as protocol
sha=lambda raw:hashlib.sha256(raw).hexdigest()
inventory=json.loads((base/'inventory.json').read_text())
for name,expected in inventory['files'].items():
 p=base/name;assert p.resolve().is_relative_to(base) and not p.is_symlink()
 raw=p.read_bytes();assert expected=={'bytes':len(raw),'sha256':sha(raw)},name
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
 assert totals==dict(tests=1411,failures=0,errors=0,skipped=0) and len(suites)==138
 assert obj(jdk+'/build.json')=={'junit':dict(totals,suites=138),'plugin_sha256':inventory['artifacts'][jdk]}
 diff=obj('jar-diff.json')[jdk];assert not diff['removed']
 assert diff['added'] and all(n.startswith('dev/stargenesis/paper/ProgramPlayerStore') for n in diff['added'])
 allowed=tuple('dev/stargenesis/paper/'+n for n in ['ProgramEditorMenu','ProgramDebugMenu','LaboratoryMenu','DesignCloneMenu','DesignExportMenu','StarGenesisPlugin'])
 assert all(n.startswith(allowed) for n in diff['changed'])
assert all(r['exit_code']==0 for r in obj('build-commands.json'))
for label in ['compile','focused','focused-fixed','focused-complete']:assert obj(label+'-command.json')['exit_code']==1
assert 'Tests run: 13, Failures: 2, Errors: 0, Skipped: 0' in text('focused-complete.log')
assert 'Tests run: 45, Failures: 0, Errors: 0, Skipped: 0' in text('focused-verified.log')
assert obj('focused-verified-command.json')['exit_code']==0
with tarfile.open(fileobj=io.BytesIO(payload['first-focused-reports.tar.gz'])) as archive:
 suite=ET.fromstring(archive.extractfile('stargenesis-paper/target/surefire-reports/TEST-dev.stargenesis.paper.ProgramPlayerStoreTest.xml').read())
 assert suite.get('tests')=='13' and suite.get('failures')=='2'
 assert all('队列繁忙' in (f.text or '') for f in suite.iter('failure'))
assert 'Ran 32 tests' in text('support.log') and '# tests 4\n' in text('support.log') and '# fail 0\n' in text('support.log')
assert obj('support-command.json')['exit_code']==0
stages=['open-read','command-write','preview-write','save-write','run-read','debug-read','clone-read','clone-write','export-read','export-confirm-read','reset-write']
counts={'program':0,'program_hashes':0,'blueprint':0,'assembly':0,'protocol':0,'invalid_saved':0,'signed_packages':0,'exports':0,'final_files':0}
results={};records={};states={};finals={}

def decode(raw, label, key):
 owner,domain,fields=protocol.record(raw)
 if domain=='program':
  if key=='stale-fixture-program':
   previous=protocol.record(records[label]['pending-program'])[2]
   assert fields[DRAFT]==previous[DRAFT] and fields[SAVED]==previous[SAVED].replace(b'1.0.0',b'1.0.1',1)
   try:programs.read_record(raw,owner)
   except AssertionError:pass
   else:raise AssertionError('Corrupted fixture unexpectedly validated')
   counts['invalid_saved']+=1;return None
  value=programs.read_record(raw,owner);counts['program']+=1;counts['program_hashes']+=value['hashes_verified'];return value
 if domain=='laboratory':return replay.replay(raw,owner)
 if domain=='blueprint':counts['blueprint']+=1;return design.editor(fields,owner,domain)
 if domain=='assembly':
  counts['assembly']+=1
  r=design.Reader(fields['blueprint-assembly-checkpoint-v1'][:-32]);assert (r.integer(),r.integer(),r.identity())==(0x53474131,1,owner)
  doc=design.document(r.text());count=r.integer();r.end();assert 0<=count<=len(doc['components'])
  assert sha(fields['blueprint-assembly-checkpoint-v1'][:-32])==fields['blueprint-assembly-checkpoint-v1'][-32:].hex()
  return dict(document=doc,count=count)
 assert domain=='protocol-chips',domain
 counts['protocol']+=1;return protocol.checkpoint(raw)

DRAFT='program-editor-checkpoint-v1';SAVED='program-saved-v1'
for name in sorted(payload):
 if '/' in name or not name.endswith('-result.json'):continue
 label=name.removesuffix('-result.json');result=obj(name);results[label]=result
 baseline=label=='baseline-paper';mode=label.rsplit('-',1)[0];prefix='runtime-'+label+'/'
 assert result['plugin_sha256']==inventory['baseline' if baseline else 'artifacts']['java21']
 script={'baseline':'program_player_worker_smoke.mjs','fixed':'program_player_worker_smoke.mjs','menus':'program_debug_smoke.mjs','clone':'design_clone_smoke.mjs','export':'design_export_smoke.mjs','pages':'program_pages_smoke.mjs'}[mode]
 script_path=('baseline-script/' if baseline else 'source/')+'scripts/'+script
 assert result['script_sha256']==sha(payload[script_path])
 for file,key in [('server.log','server_log_sha256'),('commands.log','command_log_sha256')]:assert sha(payload[prefix+file])==result[key]
 assert obj(prefix+'ops.json')==[] and 'allow-real-settlement: false' in text(prefix+'plugins/StarGenesis/config.yml')
 assert result['lifecycle']=='completed' and not result.get('error') and not result.get('cleanup_error'),label
 failures=[key for key,value in result['checks'].items() if not value]
 if baseline:
  assert not result['passed'] and len(result['checks'])==51
  assert set(failures)=={stage+'_'+check for stage in stages for check in ['storage_on_worker','global_heartbeat_before_release','player_heartbeat_before_release']}
 else:assert result['passed'] and not failures,label
 lives=result['lifecycles'];assert all(r['ready'] for r in lives)
 if mode in ['baseline','fixed']:
  assert len(lives)==(1 if baseline else 3) and all(r['exit_code']==0 and r['signal'] is None for r in lives)
  fixture=result['fixture'];assert fixture['compile_exit']==fixture['archive_exit']==0
  for file,digest in fixture['sources'].items():assert sha(payload[('baseline-script/' if baseline else 'source/')+'scripts/fixtures/program-player-worker/'+file])==digest
 else:assert len(lives)==2 and lives[0]['signal']=='SIGKILL' and lives[1]['exit_code']==0,label
 records[label]={};states[label]={}
 for key,row in result['checkpoints'].items():
  raw=payload[prefix+'checkpoints/'+key+'.state'];assert sha(raw)==(row if isinstance(row,str) else row['sha256'])
  owner,domain,fields=protocol.record(raw)
  if isinstance(row,dict):assert (owner,domain)==(row['owner'],row['domain'])
  else:assert domain=='laboratory' and owner==result['owners'][0]
  records[label][key]=raw;states[label][key]=decode(raw,label,key)
 for file,raw in payload.items():
  if file.startswith(prefix+'fixtures/') and file.endswith('.sgdesign'):
   publisher=obj(prefix+'fixtures/publisher.json');doc=design.package(raw,publisher);counts['signed_packages']+=1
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
  decode(raw,label,'final-'+domain)
  snapshots=[key for key,value in records[label].items() if protocol.record(value)[:2]==(owner,domain)]
  if snapshots:assert raw==records[label][snapshots[-1]],(label,key,snapshots[-1])
 raw=records[label];values=states[label]
 if mode=='clone':
  for domain in ['program','blueprint']:
   persisted='persisted'
   source=design.document(payload[prefix+'fixtures/'+domain+'.json'])
   design.verify_clone(values['cloned-'+domain]['draft'],source,result['owners'][0],domain)
   assert values['cloned-'+domain][persisted]==values['initial-'+domain][persisted]
   assert values['saved-'+domain]['draft']==values['saved-'+domain][persisted]
  assert raw['cloned-program']==raw['recovered-program'] and raw['saved-blueprint']==raw['recovered-blueprint']
  assert values['initial-laboratory']['tick']==0 and values['applied-laboratory']['tick']==1
  assert values['applied-assembly']['document']==values['saved-blueprint']['persisted'] and values['applied-assembly']['count']==2
 if mode=='export':
  for domain in ['program','blueprint']:
   original=values['saved-'+domain];pending=values['pending-'+domain]
   source=design.document(payload[prefix+'fixtures/'+domain+'.json'])
   design.verify_clone(original['persisted'],source,result['owners'][0],domain)
   assert pending['persisted']==original['persisted'] and pending['draft']!=original['persisted']
   assert raw['pending-'+domain]==raw['recovered-'+domain]
   for sharing in ['private','cloneable']:
    metadata=result['exports'][domain+'-'+sharing];exported=payload[prefix+'exports/'+domain+'-'+sharing+'.json']
    assert sha(exported)==metadata['sha256'] and exported==payload[prefix+'plugins/StarGenesis/design-exports/'+metadata['file']]
    doc=design.document(exported)
    assert {k:v for k,v in doc.items() if k!='metadata'}=={k:v for k,v in original['persisted'].items() if k!='metadata'}
    assert doc['metadata']['permissions']==dict(publicRead=sharing=='cloneable',allowClone=sharing=='cloneable',editors=[])
    for field in ['author','schemaVersion','source','dependencies']:assert doc['metadata'][field]==original['persisted']['metadata'][field]
   source=design.document(payload[prefix+'exports/'+domain+'-cloneable.json'])
   design.verify_clone(values['peer-saved-'+domain]['persisted'],source,result['owners'][1],domain)
   assert values['peer-cloned-'+domain]['persisted']==values['peer-initial-'+domain]['persisted']
  assert values['peer-initial-laboratory']['tick']==0 and values['peer-applied-laboratory']['tick']==1
 if mode=='pages':
  assert len(values['cloned-program']['draft']['nodes'])==254
  assert len(values['full-program']['draft']['nodes'])==256
  assert raw['pending-program']==raw['recovered-program']
  assert values['pending-program']['persisted']==values['restored-program']['persisted']==values['saved-program']['persisted']
  exported=payload[prefix+'full-export.json'];assert sha(exported)==result['export_sha256']
  assert exported==payload[prefix+'plugins/StarGenesis/design-exports/'+result['export_file']]
  doc=design.document(exported);assert len(doc['nodes'])==256 and len(doc['edges'])==3
  assert doc['nodes']==values['saved-program']['persisted']['nodes'] and doc['edges']==values['saved-program']['persisted']['edges']
  assert values['applied-laboratory']['tick']==1
  assert '已执行 256/256' in result['views']['full-debug'][51]
 if mode=='menus':
  for key,tick in [('before',0),('applied',1),('advanced',2),('before-crash',2),('recovered-applied',3)]:assert values[key]['tick']==tick
  assert raw['advanced']==raw['before-crash']
  assert 'ARITHMETIC_ERROR' in result['views']['arithmetic-error'][51]
 if mode in ['baseline','fixed']:
  raw=records[label];values=states[label];log=text(prefix+'server.log')
  for stage in stages:
   release=log.index('SGPROGRAMWORKER RELEASED '+stage);assert log.index('SGPROGRAMWORKER HELD '+stage)<release
   for kind in ['HEARTBEAT','ENTITY']:assert (log.index('SGPROGRAMWORKER '+kind+' '+stage)<release)==(not baseline)
   if not baseline:assert 'SGPROGRAMWORKER HELD '+stage+' global=false thread=StarGenesis-program-player-storage' in log
  assert raw['initial']==raw['after_read'] and raw['peer_initial']==raw['peer_final']
  assert raw['after_save']==raw['after_run']==raw['after_debug']==raw['before_clone']
  assert raw['after_clone']==raw['before_export']==raw['after_export']
  assert values['after_command']['draft']['nodes'][0]['parameters']['field']=='resource_north'
  assert values['after_preview']['preview']==values['after_command']['draft']
  assert values['after_save']['draft']==values['after_save']['persisted']
  assert values['after_clone']['persisted']==values['after_save']['persisted']
  source=design.document(payload[prefix+'fixtures/program.json'])
  design.verify_clone(values['after_clone']['draft'],source,result['owners'][0],'program')
  assert values['after_reset']['parameter']==0 and values['after_reset']['persisted']==values['after_save']['persisted']
  export=[design.document(v) for p,v in payload.items() if p.startswith(prefix+'plugins/StarGenesis/design-exports/') and p.endswith('.json')]
  assert len(export)==1 and export[0]['nodes']==values['after_save']['persisted']['nodes'] and export[0]['edges']==values['after_save']['persisted']['edges']
  if not baseline:
   for key,parameter in [('closed_edit',1),('before_expiry',1),('after_expiry',2),('after_disconnect',3),('after_shutdown',4),('recovered',4),('after_restart_edit',5),('final_program',5)]:assert values[key]['parameter']==parameter
   assert raw['after_shutdown']==raw['recovered']
   assert 'delay_ms=31500' in log and '超过 30 秒' in text(prefix+'commands.log')
   assert log.index('SGPROGRAMWORKER RELEASED shutdown')<log.index('StarGenesis stopped cleanly',log.index('SGPROGRAMWORKER HELD shutdown'))
assert set(results)=={'baseline-paper'}|{mode+'-'+kind for mode in ['fixed','menus','clone','export','pages'] for kind in ['paper','folia']}
for mode in ['fixed','menus','clone','export','pages']:
 assert records[mode+'-paper']==records[mode+'-folia'],mode
 assert finals[mode+'-paper']==finals[mode+'-folia'],mode
for key,raw in records['baseline-paper'].items():
 if key!='final_program':assert records['fixed-paper'][key]==raw,key
processes=obj('processes.json');assert processes['all_exited'] and not processes['live_recorded_pids']
assert not obj('secret-scan.json')['private_key_files']
assert obj('target-artifact.json')['sha256']==inventory['artifacts']['java21']
print(json.dumps(dict(passed=True,base_commit=inventory['base_commit'],payload_files=len(payload),full_junit_tests_per_jdk=1411,junit_suites=138,new_java_tests=13,focused_tests=53,python_tests=32,node_helper_tests=4,
 runtime_checks=sum(len(r['checks']) for k,r in results.items() if k!='baseline-paper'),checks_by_run={k:len(r['checks']) for k,r in results.items()},baseline_failed_checks=33,
 decoded=counts,recomputed_grid_hashes=replay.grid_hashes,independently_replayed_frames=replay.frames_verified,decoded_laboratory_records=replay.records,other_document_hashes=design.HASHES,
 recorded_pids_exited=len(processes['pids']),artifacts=inventory['artifacts'],goal_complete=False),ensure_ascii=False,indent=2))
