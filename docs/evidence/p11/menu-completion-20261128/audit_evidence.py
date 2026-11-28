"""Portable independent audit of confirmed-menu ordering and persisted edits/exports."""
import base64,hashlib,io,json,re,sys,tarfile,tempfile,xml.etree.ElementTree as ET
from pathlib import Path
sys.dont_write_bytecode=True
base=Path(sys.argv[1]).resolve();sys.path.insert(0,str(base))
import protocol_review as protocol
import review_editors as editors
import review_replays as replay
import review_clones as clones
import review_collaboration as collaboration
sha=lambda raw:hashlib.sha256(raw).hexdigest()
inventory=json.loads((base/'inventory.json').read_text())
for name,meta in inventory['files'].items():
 path=base/name;assert path.resolve().is_relative_to(base) and not path.is_symlink()
 raw=path.read_bytes();assert meta==dict(bytes=len(raw),sha256=sha(raw)),name
with tarfile.open(base/'payload.tar.gz') as archive:
 members=archive.getmembers();assert all(m.isfile() and not Path(m.name).is_absolute() and '..' not in Path(m.name).parts for m in members)
 assert len({m.name for m in members})==len(members)
 payload={m.name:archive.extractfile(m).read() for m in members}
assert set(payload)==set(inventory['payload'])
for name,raw in payload.items():assert inventory['payload'][name]==dict(bytes=len(raw),sha256=sha(raw)),name
obj=lambda name:json.loads(payload[name]);text=lambda name:payload[name].decode()
body=lambda doc:{k:v for k,v in doc.items() if k!='metadata'}
def suites(name):
 with tarfile.open(fileobj=io.BytesIO(payload[name])) as archive:
  rows=[ET.fromstring(archive.extractfile(m).read()) for m in archive.getmembers() if m.isfile() and Path(m.name).name.startswith('TEST-') and m.name.endswith('.xml')]
 return dict({key:sum(int(s.get(key,0)) for s in rows) for key in ['tests','failures','errors','skipped']},suites=len(rows))
for folder in ['java21','java25']:
 totals=suites(folder+'/reports.tar.gz');assert totals==dict(tests=1475,failures=0,errors=0,skipped=0,suites=142),(folder,totals)
 assert obj(folder+'/build.json')==dict(junit=totals,plugin_sha256=inventory['artifacts'][folder])
 assert 'BUILD SUCCESS' in text(folder+'/verify.log')
assert obj('dual-build-command.json')['exit_code']==0
assert all(row['exit_code']==0 for row in obj('build-commands.json'))
for prefix in ['','baseline/']:
 hashes=obj(prefix+'source-hashes.json');assert len(hashes)==399
 for name,digest in hashes.items():assert sha(payload[prefix+'source/'+name])==digest
changed={p for p,h in obj('source-hashes.json').items() if obj('baseline/source-hashes.json')[p]!=h}
assert changed=={'stargenesis-paper/src/main/java/dev/stargenesis/paper/'+name+'.java' for name in ['ArenaRulesetMenu','DesignCloneMenu','DesignExportMenu']}
for name,origin in obj('reviewer-origins.json').items():assert sha((base/name).read_bytes())==origin['sha256']
assert obj('support-command.json')['exit_code']==0 and 'Ran 32 tests' in text('support.log') and '# tests 4\n' in text('support.log') and '# fail 0\n' in text('support.log')
assert obj('target-artifact.json')['sha256']==inventory['artifacts']['java21']
results={name.removesuffix('-result.json'):obj(name) for name in payload if '/' not in name and name.endswith('-result.json')}
assert set(results)=={'baseline-paper','baseline-seeded-paper','baseline-preview-paper'}|{mode+'-'+kind for mode in ['fixed','export','interaction','collaboration'] for kind in ['paper','folia']}
counts=dict(player_records=0,invalid_saved_fixtures=0,empty_records=0,editor_records=0,protocol_records=0,laboratory_records=0,assembly_records=0,final_player_files=0,signed_packages=0,exports=0,pending_submissions=0,published_documents=0)
finals={};snapshots={};states={};success_checks=0
def decode(raw):
 owner,domain,fields=protocol.record(raw);counts['player_records']+=1
 if not fields:counts['empty_records']+=1;return owner,domain,None
 if domain in ['program','blueprint','arena']:
  checkpoint=fields[domain+'-editor-checkpoint-v1'];r=editors.Reader(checkpoint);magic=r.number()
  if domain=='blueprint':assert magic==0x53474531 and r.text()==owner;n=r.number()
  else:
   assert magic==(0x53475031 if domain=='program' else 0x53474131) and r.number()==1 and r.identity()==owner;n=r.number()
   if domain=='program':assert 0<=r.number()<24
  assert 0<=n<=32
  saved,draft=editors.document(r.text()),editors.document(r.text());flag=r.number('B');assert flag in [0,1]
  preview=r.text() if flag else None;history=[editors.document(r.text()) for _ in range(n)];r.end()
  for doc in [saved,draft,*history]:
   assert doc['metadata']['author']==saved['metadata']['author'] and doc['metadata']['id']==saved['metadata']['id']
   assert owner==saved['metadata']['author'] or owner in saved['metadata']['permissions']['editors']
   assert doc['kind']==('ARENA_RULESET' if domain=='arena' else domain.upper())
  if preview:
   if domain=='blueprint':assert editors.shape(draft)==preview
   else:assert editors.document(preview)==draft
  saved_field='arena-ruleset-saved-v1' if domain=='arena' else domain+'-saved-v1'
  assert set(fields)<={domain+'-editor-checkpoint-v1',saved_field}
  persisted=editors.document(fields[saved_field]) if saved_field in fields else None
  if persisted:assert owner==persisted['metadata']['author'] or owner in persisted['metadata']['permissions']['editors']
  state=dict(saved=saved,draft=draft,persisted=persisted,preview=preview,history=history);counts['editor_records']+=1
 elif domain=='laboratory':state=replay.replay(raw,owner);counts['laboratory_records']+=1
 elif domain.startswith('protocol-'):state=protocol.checkpoint(raw);counts['protocol_records']+=1
 elif domain=='assembly':
  assert set(fields)=={'blueprint-assembly-checkpoint-v1'}
  encoded=fields['blueprint-assembly-checkpoint-v1'];assert sha(encoded[:-32])==encoded[-32:].hex();r=editors.Reader(encoded[:-32])
  assert (r.number(),r.number(),r.identity())==(0x53474131,1,owner)
  doc=editors.document(r.text());progress=r.number();assert 0<=progress<=len(doc['components']);r.end()
  state=dict(document=doc,progress=progress);counts['assembly_records']+=1
 else:raise AssertionError(domain)
 return owner,domain,state
def submission(raw):
 assert sha(raw[:-32])==raw[-32:].hex();r=editors.Reader(raw[:-32]);assert (r.number(),r.number())==(0x53475231,3)
 actor=r.identity();fingerprint=r.text(True);assert fingerprint=='' or len(fingerprint)==64
 assert r.number('q')>0
 doc=editors.document(r.text());r.end();assert actor==doc['metadata']['author'] or actor in doc['metadata']['permissions']['editors']
 counts['pending_submissions']+=1;return doc
scripts={'export':'design_export_smoke.mjs','interaction':'arena_editor_interactions_smoke.mjs','collaboration':'arena_collaboration_smoke.mjs'}
case_titles={'program-clone':('确认复制设计到草稿','有限行为图编辑器','创世实验室'),'blueprint-clone':('确认复制设计到草稿','星舰蓝图编辑器','创世实验室'),
 'arena-clone':('确认复制竞技规则','竞技规则集编辑器','星舰蓝图编辑器'),'arena-edit':('确认编辑已发布规则','竞技规则集编辑器','星舰蓝图编辑器'),
 **{d+'-export':('确认导出已保存设计','Crafting','创世实验室') for d in ['program','blueprint','arena']},'map-undo':('竞技地图编辑器','竞技规则集编辑器','星舰蓝图编辑器')}
for label,result in sorted(results.items()):
 prefix='runtime-'+label+'/';log=text(prefix+'server.log');mode=label.split('-')[0];baseline=mode=='baseline'
 failed=label in ['baseline-paper','baseline-seeded-paper']
 assert result['plugin_sha256']==inventory['baseline' if baseline else 'artifacts']['java21']
 assert not result.get('cleanup_error') and 'real-settlement=disabled' in log
 assert 'allow-real-settlement: false' in text(prefix+'plugins/StarGenesis/config.yml')
 if mode!='collaboration':assert obj(prefix+'ops.json')==[]
 if mode in ['fixed','baseline']:
  script='first-script/menu_completion_smoke.mjs' if failed else 'baseline-script/menu_completion_smoke.mjs' if baseline else 'source/scripts/menu_completion_smoke.mjs'
  assert result['script_sha256']==sha(payload[script])
  fixture=result['fixture'];assert fixture['compile_exit']==fixture['archive_exit']==0
  for name,digest in fixture['sources'].items():
   source='first-fixture/'+name if label=='baseline-paper' and name.endswith('.java') else 'source/scripts/fixtures/menu-requests/'+name
   assert sha(payload[source])==digest,(label,name)
 else:assert result['script_sha256']==sha(payload['source/scripts/'+scripts[mode]])
 for file,key in [('server.log','server_log_sha256'),('commands.log','command_log_sha256')]:
  if key in result:assert result[key]==sha(payload[prefix+file])
 lives=result['lifecycles'];assert all(l['ready'] for l in lives)
 if mode in ['fixed','baseline']:assert len(lives)==1 and lives[0]['exit_code']==0 and lives[0]['signal'] is None
 else:assert len(lives)==2 and lives[0]['signal']=='SIGKILL' and lives[1]['exit_code']==0
 if failed:
  assert obj(label+'-command.json')['exit_code']==1 and not result['passed'] and not result['checks'] and result['lifecycle']=='running'
  assert ('Timeout menurequest seed arena' if label=='baseline-paper' else 'Timeout arena preview') in result['error']
  if label=='baseline-paper':assert 'NoSuchFieldException: publishedDesigns' in log
  else:assert '规则预览 可保存' in text(prefix+'commands.log')
 else:
  assert obj(label+'-command.json')['exit_code']==0 and not result.get('error')
  failures={name for name,ok in result['checks'].items() if not ok}
  assert len(result['checks'])=={'baseline':37,'fixed':37,'export':25,'interaction':31,'collaboration':22}[mode]
  if baseline:
   expected={case+'_'+suffix for case in case_titles if case!='map-undo' for suffix in ['preserves_origin_while_new_pending','newest_menu_opens']}
   expected|={d+'-export_releases_busy' for d in ['program','blueprint','arena']}
   expected|={'map_undo_preserves_origin_while_new_pending','map_undo_newest_menu_opens'}
   assert failures==expected and len(failures)==19 and not result['passed']
  else:assert not failures and result['passed'];success_checks+=len(result['checks'])
 if mode in ['fixed','baseline'] and not failed:
  assert result['lifecycle']=='finished' and 'Gate timed out' not in log and 'SGMENUREQUEST ERROR' not in log
  for name,row in result['fences'].items():
   encoded=base64.b64encode(row['title'].encode()).decode();assert f"SGMENUREQUEST FENCE {name} title={encoded} busy={row['busy']} owned=true" in log and row['owned']
  for case,(origin,old,new) in case_titles.items():
   first=result['fences'][case+'-old-done'];last=result['fences'][case+'-new-done']
   assert (first['title'],last['title'])==((old,old) if baseline else (origin,new))
   if not baseline:assert first['busy']=='false'
   assert log.index(f'SGMENUREQUEST HELD {case}-old ')<log.index(f'SGMENUREQUEST HELD {case}-new ')<log.index(f'SGMENUREQUEST RELEASED {case}-old\n')<log.index(f'SGMENUREQUEST FENCE {case}-old-done ')<log.index(f'SGMENUREQUEST RELEASED {case}-new\n')<log.index(f'SGMENUREQUEST FENCE {case}-new-done ')
 finals[label]={};snapshots[label]={};states[label]={};candidates={}
 for name,raw in payload.items():
  if not name.startswith(prefix):continue
  if name.endswith('.state'):
   if mode=='export' and name==prefix+'checkpoints/stale-fixture-program.state':
    owner,domain,fields=protocol.record(raw);assert domain=='program'
    expected=protocol.record(payload[prefix+'checkpoints/pending-program.state'])[2]
    assert set(fields)==set(expected) and fields['program-editor-checkpoint-v1']==expected['program-editor-checkpoint-v1']
    assert fields['program-saved-v1']==expected['program-saved-v1'].replace(b'1.0.0',b'1.0.1',1)
    bad=json.loads(fields['program-saved-v1']);digest=bad['metadata'].pop('hash')
    assert sha(json.dumps(bad,sort_keys=True,ensure_ascii=False,separators=(',',':')).encode())!=digest
    state=None;counts['player_records']+=1;counts['invalid_saved_fixtures']+=1
   else:owner,domain,state=decode(raw)
   if '/plugins/StarGenesis/player-state/' in name:
    assert name==prefix+'plugins/StarGenesis/player-state/'+owner+'/'+domain+'.state';counts['final_player_files']+=1;finals[label][(owner,domain)]=raw
   elif name.startswith(prefix+'checkpoints/'):
    key=Path(name).stem;snapshots[label][key]=raw;states[label][key]=state
  if name.startswith(prefix+'plugins/StarGenesis/published-designs/') and name.endswith('.json'):
   doc=editors.document(raw);m=doc['metadata'];counts['published_documents']+=1
   assert name==prefix+'plugins/StarGenesis/published-designs/'+sha(m['id']['value'].encode())+'/'+m['version']+'-'+m['hash']+'.json'
  if name.startswith(prefix+'plugins/StarGenesis/arena-reviews/pending/') and name.endswith('.submission'):
   doc=submission(raw);digest=doc['metadata']['hash'];assert Path(name).name==digest+'.submission';candidates[digest]=doc
  if name.startswith(prefix+'fixtures/') and name.endswith('.sgdesign'):
   doc=clones.package(raw,obj(prefix+'fixtures/publisher.json'));counts['signed_packages']+=1
   assert raw==payload[prefix+'plugins/StarGenesis/design-library/'+sha(raw)+'.sgdesign']
   assert doc==editors.document(payload[name.removesuffix('.sgdesign')+'.json'])
  if name.startswith(prefix+'exports/') and name.endswith('.sgdesign'):
   doc=clones.package(raw,obj(prefix+'fixtures/owner-publisher.json'));counts['signed_packages']+=1
   assert raw==payload[prefix+'plugins/StarGenesis/design-library/'+sha(raw)+'.sgdesign']
   assert doc==editors.document(payload[name.removesuffix('.sgdesign')+'.json'])
  if name.startswith(prefix+'plugins/StarGenesis/design-exports/') and name.endswith('.json'):
   doc=editors.document(raw);counts['exports']+=1
   assert raw==json.dumps(doc,ensure_ascii=False,sort_keys=True,separators=(',',':')).encode()
   assert Path(name).name==doc['metadata']['author']+'-'+doc['kind'].lower()+'-'+doc['metadata']['hash']+'.json'
 for name,meta in result['checkpoints'].items():
  raw=snapshots[label][name];assert sha(raw)==meta['sha256'] and protocol.record(raw)[:2]==(meta['owner'],meta['domain'])
 if failed:continue
 raw=snapshots[label];v=states[label]
 if mode in ['baseline','fixed']:
  for domain in ['program','blueprint']:
   original=v[domain+'-clone-before'];cloned=v[domain+'-clone-after']
   source=editors.document(payload[prefix+'fixtures/'+domain+'.json'])
   clones.verify_clone(cloned['draft'],source,result['owners'][0],domain)
   assert cloned['persisted']==original['persisted']
  source=editors.document(payload['source/stargenesis-design/src/main/resources/examples/arena_ruleset-v2.json'])
  cloned=v['arena-clone-after'];assert body(cloned['draft'])==body(source)
  assert cloned['persisted']==v['arena-clone-before']['persisted']
  assert cloned['draft']['metadata']['dependencies']==[{k:source['metadata'][k] for k in ['id','version','hash']}]
  source=editors.document(payload[prefix+'fixtures/arena.json']);edited=v['arena-edit-after']
  assert edited['saved']==source and edited['history']==[source] and body(edited['draft'])==body(source)
  assert edited['draft']['metadata']['version']=='1.1.1' and edited['persisted']==v['arena-edit-before']['persisted']
  for domain in ['program','blueprint','arena']:
   assert raw[domain+'-export-before']==raw[domain+'-export-after']
   for meta in result['exports'][domain]:assert sha(payload[prefix+'plugins/StarGenesis/design-exports/'+meta['name']])==meta['sha256']
   docs=[editors.document(data) for name,data in payload.items() if name.startswith(prefix+'plugins/StarGenesis/design-exports/') and name.endswith('.json')]
   exported=next(doc for doc in docs if doc['metadata']['id']['value']=='completion:export-'+domain)
   original=v[domain+'-export-before']['persisted'];assert body(exported)==body(original)
   for key in ['author','schemaVersion','source','dependencies']:assert exported['metadata'][key]==original['metadata'][key]
   assert exported['metadata']['permissions']==dict(publicRead=False,allowClone=False,editors=[])
  assert raw['legacy-cloned']==raw['map-undo-after'] and v['map-undo-after']['draft'].get('layout') is None
  assert v['map-undo-after']['draft']['metadata']['schemaVersion']==1 and not v['map-undo-after']['history']
 if mode=='export':
  for domain in ['program','blueprint']:
   original=v['saved-'+domain];pending=v['pending-'+domain]
   clones.verify_clone(original['persisted'],editors.document(payload[prefix+'fixtures/'+domain+'.json']),result['owners'][0],domain)
   assert pending['persisted']==original['persisted'] and pending['draft']!=original['persisted']
   assert raw['pending-'+domain]==raw['recovered-'+domain]
   for sharing in ['private','cloneable']:
    meta=result['exports'][domain+'-'+sharing];exported=payload[prefix+'exports/'+domain+'-'+sharing+'.json']
    assert sha(exported)==meta['sha256'] and exported==payload[prefix+'plugins/StarGenesis/design-exports/'+meta['file']]
    doc=editors.document(exported);assert body(doc)==body(original['persisted'])
    assert doc['metadata']['permissions']==dict(publicRead=sharing=='cloneable',allowClone=sharing=='cloneable',editors=[])
    for key in ['author','schemaVersion','source','dependencies']:assert doc['metadata'][key]==original['persisted']['metadata'][key]
   source=editors.document(payload[prefix+'exports/'+domain+'-cloneable.json'])
   clones.verify_clone(v['peer-saved-'+domain]['persisted'],source,result['owners'][1],domain)
   assert v['peer-cloned-'+domain]['persisted']==v['peer-initial-'+domain]['persisted']
 if mode=='interaction':
  assert len(result['view_actions'])==44 and all(a['before']==a['after'] for a in result['view_actions'])
  assert len(result['mutation_failures'])==7 and all(f['before']==f['after'] and f['view']==f['after_view'] for f in result['mutation_failures'])
  assert len(result['submission_failures'])==2
  for failure in result['submission_failures']:
   assert failure['before']['sha256']!=failure['after']['sha256'] and failure['queue_before']==failure['queue_after']
   assert any('规则集已保存，但提交审核失败' in line for line in failure['messages'])
   assert not any('竞技规则集操作未应用' in line for line in failure['messages'])
  assert len(result['review_gates'])==2 and all(g['before']==g['after'] for g in result['review_gates'])
  assert v['width-edited']['draft']['width']==17 and v['preview-before-noops']['preview'] is not None
  assert dict(x=6,y=7) in v['map-edited']['draft']['layout']['obstacles']
  assert v['spawn-moved']['draft']['layout']['teams'][0]['spawns'][0]==dict(x=1,y=0)
  assert v['spawn-moved']['draft']==v['view-saved']['saved']
  for key,version in [('saved-before-review-retry','1.0.1'),('second-review-submitted','1.0.2'),('saved-before-crash','1.0.3')]:
   state=v[key];assert state['draft']==state['saved']==state['persisted'] and state['preview'] is None and not state['history']
   assert state['saved']['metadata']['version']==version
  assert raw['saved-before-review-retry']==raw['review-submitted']
  assert raw['saved-before-crash']==raw['before-crash']==raw['recovered']==raw['final']
  assert candidates=={v[key]['saved']['metadata']['hash']:v[key]['saved'] for key in ['saved-before-review-retry','second-review-submitted','saved-before-crash']}
  for filename,row in result['queue_snapshots']['final'].items():
   encoded=payload[prefix+'checkpoints/'+filename]
   assert sha(encoded)==row['sha256'] and encoded==payload[prefix+'plugins/StarGenesis/arena-reviews/pending/'+filename]
reviews={}
with tempfile.TemporaryDirectory(prefix='sg-completion-audit-') as temporary:
 collaboration.ROOT=Path(temporary);values={}
 for kind in ['paper','folia']:
  label='collaboration-'+kind;prefix='runtime-'+label+'/';folder=collaboration.ROOT/kind;folder.mkdir()
  for name,data in payload.items():
   if not name.startswith(prefix):continue
   relative=name[len(prefix):]
   if relative.startswith('plugins/StarGenesis/'):relative=relative[len('plugins/StarGenesis/'):]
   target=folder/relative;target.parent.mkdir(parents=True,exist_ok=True);target.write_bytes(data)
  (folder/'result.json').write_bytes(payload[label+'-result.json'])
  (folder/'runtime-script.mjs').write_bytes(payload['source/scripts/arena_collaboration_smoke.mjs'])
  value=collaboration.review(kind);reviews[kind]=value[0];values[kind]=value[1:]
 assert values['paper']==values['folia']
for mode in ['fixed','export','interaction','collaboration']:
 assert finals[mode+'-paper']==finals[mode+'-folia'],mode
 assert snapshots[mode+'-paper']==snapshots[mode+'-folia'],mode
assert snapshots['baseline-preview-paper']==snapshots['fixed-paper']
assert counts['invalid_saved_fixtures']==2
processes=obj('processes.json');assert processes['all_exited'] and not processes['live_recorded_pids']
assert not obj('secret-scan.json')['private_key_files']
assert all(obj('regressions-'+kind+'-command.json')['exit_code']==0 for kind in ['paper','folia'])
print(json.dumps(dict(passed=True,base_commit=inventory['base_commit'],payload_files=len(payload),junit_tests_per_jdk=1475,junit_suites=142,new_java_tests=0,python_tests=32,node_helper_tests=4,
 runtime_checks=success_checks,checks_by_run={k:len(r['checks']) for k,r in results.items()},baseline_failed_checks=19,retained_driver_failures=2,
 decoded=counts,grid_hashes=replay.grid_hashes,replayed_frames=replay.frames_verified,document_hashes=editors.COUNTS['documents']+clones.HASHES+collaboration.HASHES,collaboration_reviews=reviews,
 recorded_pids_exited=len(processes['pids']),artifacts=inventory['artifacts'],goal_complete=False),ensure_ascii=False,indent=2))
