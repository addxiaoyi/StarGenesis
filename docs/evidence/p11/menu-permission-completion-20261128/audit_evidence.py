"""Portable independent audit of confirmed-menu ordering and persisted edits/exports."""
import base64,hashlib,io,json,re,sys,tarfile,tempfile,xml.etree.ElementTree as ET
from pathlib import Path
sys.dont_write_bytecode=True
base=Path(sys.argv[1]).resolve();sys.path.insert(0,str(base))
import protocol_review as protocol
import review_editors as editors
import review_replays as replay
import review_clones as clones
import ecology_review as ecology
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
assert changed=={'stargenesis-paper/src/main/java/dev/stargenesis/paper/'+name+'.java' for name in ['ArenaRulesetMenu','DesignCloneMenu','DesignExportMenu','BlueprintAssemblyMenu','BlueprintEditorMenu','ProgramEditorMenu','ProgramDebugMenu','LaboratoryMenu','EcosystemMenu','EcologyRecipeMenu','ProtocolMenu','ProtocolInboxMenu']}
for name,origin in obj('reviewer-origins.json').items():assert sha((base/name).read_bytes())==origin['sha256']
assert obj('support-command.json')['exit_code']==0 and 'Ran 32 tests' in text('support.log') and '# tests 4\n' in text('support.log') and '# fail 0\n' in text('support.log')
assert obj('target-artifact.json')['sha256']==inventory['artifacts']['java21']
results={name.removesuffix('-result.json'):obj(name) for name in payload if '/' not in name and name.endswith('-result.json')}
assert set(results)=={'baseline-paper','fixed-paper','fixed-folia','completion-paper','completion-folia'}
counts=dict(player_records=0,empty_records=0,editor_records=0,protocol_records=0,laboratory_records=0,assembly_records=0,ecology_records=0,final_player_files=0,signed_packages=0,exports=0)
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
 elif domain=='ecology':
  assert set(fields)=={'ecosystem-checkpoint-v4'};state=ecology.ecology(fields['ecosystem-checkpoint-v4'])
  assert state['world_id']=='eco-'+owner.replace('-','');counts['ecology_records']+=1
 else:raise AssertionError(domain)
 return owner,domain,state
case_titles={'program-clone':('确认复制设计到草稿','有限行为图编辑器','创世实验室'),'blueprint-clone':('确认复制设计到草稿','星舰蓝图编辑器','创世实验室'),
 'arena-clone':('确认复制竞技规则','竞技规则集编辑器','星舰蓝图编辑器'),'arena-edit':('确认编辑已发布规则','竞技规则集编辑器','星舰蓝图编辑器'),
 **{d+'-export':('确认导出已保存设计','Crafting','创世实验室') for d in ['program','blueprint','arena']},'map-undo':('竞技地图编辑器','竞技规则集编辑器','星舰蓝图编辑器')}
permission_cases={'program-clone','blueprint-clone','arena-clone','arena-edit','program-export','blueprint-export','arena-export','program-preview','blueprint-preview','assembly-reset','laboratory-step','debug-apply','ecology-step','ecology-genome','recipe-add','recipe-remove','protocol-chip','inbox-page','arena-preview'}
for label,result in sorted(results.items()):
 prefix='runtime-'+label+'/';log=text(prefix+'server.log');commands=text(prefix+'commands.log');mode=label.split('-')[0];baseline=mode=='baseline';permission=mode!='completion'
 assert result['plugin_sha256']==inventory['baseline' if baseline else 'artifacts']['java21']
 assert obj(label+'-command.json')['exit_code']==0 and not result.get('error') and not result.get('cleanup_error')
 assert result['lifecycle']=='finished' and 'real-settlement=disabled' in log and 'allow-real-settlement: false' in text(prefix+'plugins/StarGenesis/config.yml')
 assert obj(prefix+'ops.json')==[]
 script='baseline-script/menu_permission_smoke.mjs' if baseline else 'source/scripts/'+('menu_permission_smoke.mjs' if permission else 'menu_completion_smoke.mjs')
 assert result['script_sha256']==sha(payload[script])
 fixture=result['fixture'];assert fixture['compile_exit']==fixture['archive_exit']==0
 for name,digest in fixture['sources'].items():assert sha(payload['source/scripts/fixtures/menu-requests/'+name])==digest
 lives=result['lifecycles'];assert len(lives)==1 and lives[0]['ready'] and lives[0]['exit_code']==0 and lives[0]['signal'] is None
 assert len(result['checks'])==(116 if baseline else 154 if permission else 37)
 failures={name for name,ok in result['checks'].items() if not ok}
 if baseline:
  expected={case+'-new_'+suffix for case in permission_cases-{'arena-preview'} for suffix in ['preserves_origin','releases_busy','authorized_menu_opens']}
  assert failures==expected and len(failures)==54 and not result['passed']
 else:assert result['passed'] and not failures;success_checks+=len(result['checks'])
 assert 'Gate timed out' not in log and 'SGMENUREQUEST ERROR' not in log
 for name,row in result['fences'].items():
  encoded=base64.b64encode(row['title'].encode()).decode();assert f"SGMENUREQUEST FENCE {name} title={encoded} busy={row['busy']} owned=true" in log and row['owned']
 if permission:
  scenarios=result['scenarios'];assert len(scenarios)==38 and {s['name'] for s in scenarios}==permission_cases
  for scenario in scenarios:
   key=scenario['label'];first=result['fences'][key+'-old-done']
   start=commands.index('CONSOLE > menurequest hold '+key+'-old ');end=commands.index('CONSOLE > menurequest release '+key+'-old\n',start)
   permission_id=re.search(r'permission (permission-\d+) '+result['owners'][0]+' '+scenario['feature']+r' false\n',commands[start:end]).group(1)
   assert log.index('SGMENUREQUEST HELD '+key+'-old ')<log.index('SGMENUREQUEST PERMISSION '+permission_id+' allowed=false')<log.index('SGMENUREQUEST RELEASED '+key+'-old\n')<log.index('SGMENUREQUEST FENCE '+key+'-old-done ')
   if scenario['competing']:
    last=result['fences'][key+'-new-done'];lost=baseline and scenario['name']!='arena-preview'
    assert (first['title'],last['title'])==('Crafting','Crafting') if lost else (first['title']!='Crafting' and last['title']==scenario['next_title'])
    if not lost:assert first['busy']=='false'
    assert log.index('SGMENUREQUEST HELD '+key+'-new ')<log.index('SGMENUREQUEST PERMISSION '+permission_id+' allowed=false')
    assert log.index('SGMENUREQUEST FENCE '+key+'-old-done ')<log.index('SGMENUREQUEST RELEASED '+key+'-new\n')<log.index('SGMENUREQUEST FENCE '+key+'-new-done ')
   else:assert first['title']=='Crafting'
  if not baseline:
   assert len(result['normal_scenarios'])==19 and {s['name'] for s in result['normal_scenarios']}==permission_cases
   for scenario in result['normal_scenarios']:
    row=result['fences'][scenario['label']+'-done']
    assert row['title']=='Crafting' if scenario['name'].endswith('-export') else row['busy']=='false' and row['title']!='Crafting'
 else:
  for case,(origin,old,new) in case_titles.items():
   first=result['fences'][case+'-old-done'];last=result['fences'][case+'-new-done'];assert (first['title'],last['title'])==(origin,new) and first['busy']=='false'
   assert log.index(f'SGMENUREQUEST HELD {case}-old ')<log.index(f'SGMENUREQUEST HELD {case}-new ')<log.index(f'SGMENUREQUEST RELEASED {case}-old\n')<log.index(f'SGMENUREQUEST FENCE {case}-old-done ')<log.index(f'SGMENUREQUEST RELEASED {case}-new\n')<log.index(f'SGMENUREQUEST FENCE {case}-new-done ')
 finals[label]={};snapshots[label]={};states[label]={}
 for name,raw in payload.items():
  if not name.startswith(prefix):continue
  if name.endswith('.state'):
   owner,domain,state=decode(raw)
   if '/plugins/StarGenesis/player-state/' in name:
    assert name==prefix+'plugins/StarGenesis/player-state/'+owner+'/'+domain+'.state';counts['final_player_files']+=1;finals[label][(owner,domain)]=raw
   elif name.startswith(prefix+'checkpoints/'):
    key=Path(name).stem;snapshots[label][key]=raw;states[label][key]=state
  if name.startswith(prefix+'fixtures/') and name.endswith('.sgdesign'):
   doc=clones.package(raw,obj(prefix+'fixtures/publisher.json'));counts['signed_packages']+=1
   assert raw==payload[prefix+'plugins/StarGenesis/design-library/'+sha(raw)+'.sgdesign'] and doc==editors.document(payload[name.removesuffix('.sgdesign')+'.json'])
  if name.startswith(prefix+'plugins/StarGenesis/design-exports/') and name.endswith('.json'):
   doc=editors.document(raw);counts['exports']+=1
   assert raw==json.dumps(doc,ensure_ascii=False,sort_keys=True,separators=(',',':')).encode()
   assert Path(name).name==doc['metadata']['author']+'-'+doc['kind'].lower()+'-'+doc['metadata']['hash']+'.json'
 for name,meta in result['checkpoints'].items():
  raw=snapshots[label][name];assert sha(raw)==meta['sha256'] and protocol.record(raw)[:2]==(meta['owner'],meta['domain'])
 raw=snapshots[label];v=states[label];owner=result['owners'][0]
 source_rules=editors.document(payload['source/stargenesis-design/src/main/resources/examples/arena_ruleset-v2.json'])
 source_edit=editors.document(payload[prefix+'fixtures/arena.json'])
 def clone_relation(domain,before,after):
  if domain in ['program','blueprint']:clones.verify_clone(after['draft'],editors.document(payload[prefix+'fixtures/'+domain+'.json']),owner,domain)
  else:
   assert body(after['draft'])==body(source_rules)
   assert after['draft']['metadata']['dependencies']==[{k:source_rules['metadata'][k] for k in ['id','version','hash']}]
  assert after['persisted']==before['persisted']
 def edit_relation(before,after):
  assert after['saved']==source_edit and after['history']==[source_edit] and body(after['draft'])==body(source_edit)
  assert after['draft']['metadata']['version']=='1.1.1' and after['persisted']==before['persisted']
 def export_relation(domain,before,after):
  assert before==after
  exported=[editors.document(data) for name,data in payload.items() if name.startswith(prefix+'plugins/StarGenesis/design-exports/') and name.endswith('.json')]
  doc=next(d for d in exported if d['metadata']['id']['value']=='completion:export-'+domain);original=before['persisted']
  assert body(doc)==body(original) and doc['metadata']['permissions']==dict(publicRead=False,allowClone=False,editors=[])
  for key in ['author','schemaVersion','source','dependencies']:assert doc['metadata'][key]==original['metadata'][key]
 if permission:
  for scenario in result['scenarios']+result.get('normal_scenarios',[]):
   name,key,domain=scenario['name'],scenario['label'],scenario['domain'];before,after=v[key+'-before'],v[key+'-after']
   if name.endswith('-clone'):clone_relation(domain,before,after)
   elif name=='arena-edit':edit_relation(before,after)
   elif name.endswith('-export'):export_relation(domain,before,after)
   elif name.endswith('-preview'):
    assert after['preview'] is not None and before['draft']==after['draft'] and before['persisted']==after['persisted']
   elif name=='assembly-reset':assert after['progress']==0 and after['document']==v['saved-blueprint']['persisted']
   elif name in ['laboratory-step','debug-apply']:assert after['tick']==before['tick']+1
   elif name=='ecology-step':assert after['tick']==before['tick']+1 and after['conserved_matter']==before['conserved_matter']
   elif name=='ecology-genome':
    assert after['tick']==before['tick'] and after['conserved_energy']==before['conserved_energy'] and after['conserved_matter']==before['conserved_matter']
    assert after['organisms'][0]['genome']==[min(4,before['organisms'][0]['genome'][0]+1),*before['organisms'][0]['genome'][1:]]
    assert after['organisms'][1:]==before['organisms'][1:]
   elif name in ['recipe-add','recipe-remove']:
    assert after['tick']==before['tick'] and len(after['reactions'])==len(before['reactions'])+(1 if name=='recipe-add' else -1)
    assert after['organisms']==before['organisms'] and after['inventory']==before['inventory']
   elif name=='protocol-chip':
    assert after['unlocked']==['genesis:protocol']
    assert after['equipped']==('' if not before['unlocked'] or before['equipped'] else 'genesis:protocol')
   elif name=='inbox-page':assert raw[key+'-before']==raw[key+'-after']
   else:raise AssertionError(name)
 else:
  for domain in ['program','blueprint','arena']:
   clone_relation(domain,v[domain+'-clone-before'],v[domain+'-clone-after'])
   export_relation(domain,v[domain+'-export-before'],v[domain+'-export-after'])
  edit_relation(v['arena-edit-before'],v['arena-edit-after'])
  assert raw['legacy-cloned']==raw['map-undo-after'] and v['map-undo-after']['draft'].get('layout') is None
  assert v['map-undo-after']['draft']['metadata']['schemaVersion']==1 and not v['map-undo-after']['history']
for mode in ['fixed','completion']:
 assert finals[mode+'-paper']==finals[mode+'-folia'],mode
 assert snapshots[mode+'-paper']==snapshots[mode+'-folia'],mode
for name,raw in snapshots['baseline-paper'].items():assert raw==snapshots['fixed-paper'][name],name
processes=obj('processes.json');assert processes['all_exited'] and not processes['live_recorded_pids'] and not obj('secret-scan.json')['private_key_files']
print(json.dumps(dict(passed=True,base_commit=inventory['base_commit'],payload_files=len(payload),junit_tests_per_jdk=1475,junit_suites=142,new_java_tests=0,python_tests=32,node_helper_tests=4,
 runtime_checks=success_checks,checks_by_run={k:len(r['checks']) for k,r in results.items()},baseline_failed_checks=54,permission_case_count=19,
 decoded=counts,grid_hashes=replay.grid_hashes,replayed_frames=replay.frames_verified,document_hashes=editors.COUNTS['documents']+clones.HASHES,
 recorded_pids_exited=len(processes['pids']),artifacts=inventory['artifacts'],goal_complete=False),ensure_ascii=False,indent=2))
