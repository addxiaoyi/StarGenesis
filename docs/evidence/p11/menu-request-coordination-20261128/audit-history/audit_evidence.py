"""Portable source, build, scheduler-order and persisted-state audit; uses no production codec."""
import base64,hashlib,io,json,re,sys,tarfile,xml.etree.ElementTree as ET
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

def suites(name):
 with tarfile.open(fileobj=io.BytesIO(payload[name])) as archive:
  rows=[ET.fromstring(archive.extractfile(m).read()) for m in archive.getmembers() if m.isfile() and Path(m.name).name.startswith('TEST-') and m.name.endswith('.xml')]
 return dict({key:sum(int(s.get(key,0)) for s in rows) for key in ['tests','failures','errors','skipped']},suites=len(rows))
for folder in ['java21','final-java21','final-java25']:
 totals=suites(folder+'/reports.tar.gz');assert totals==dict(tests=1475,failures=0,errors=0,skipped=0,suites=142),(folder,totals)
 assert obj(folder+'/build.json')==dict(junit=totals,plugin_sha256=inventory['artifacts'][folder])
assert inventory['artifacts']['java21']==inventory['artifacts']['final-java21']
for folder in ['java25','java25-retry']:
 assert 'Cannot load from object array because "this.hashes" is null' in text(folder+'/verify.log')
 assert suites(folder+'/reports.tar.gz')==dict(tests=326,failures=0,errors=0,skipped=0,suites=38)
assert 'com.sun.tools.javac.util.UnsharedNameTable.fromValidUtf' in text('java25-retry/verify.log')
assert obj('focused-command.json')['exit_code']==1 and 'Tests run: 95, Failures: 0, Errors: 5' in text('focused.log')
assert obj('focused-owned-command.json')['exit_code']==0 and 'Tests run: 95, Failures: 0, Errors: 0' in text('focused-owned.log')
assert obj('java25-fork-diagnostic-command.json')['exit_code']==0
assert 'deprecated and marked for removal' in text('java25-fork-diagnostic.log')
for stage in ['','final-']:
 for name,digest in obj(stage+'source-hashes.json').items():assert sha(payload[stage+'source/'+name])==digest
assert len(obj('source-hashes.json'))==len(obj('final-source-hashes.json'))==399
changed={p for p,h in obj('source-hashes.json').items() if obj('final-source-hashes.json')[p]!=h}
assert changed=={'stargenesis-paper/src/test/java/dev/stargenesis/paper/PlayerMenuRequestsTest.java'}
for name,origin in obj('reviewer-origins.json').items():assert sha((base/name).read_bytes())==origin['sha256']
assert obj('support-command.json')['exit_code']==0 and 'Ran 32 tests' in text('support.log') and '# tests 4\n' in text('support.log') and '# fail 0\n' in text('support.log')
assert obj('baseline.json')['commands'][-1]['exit_code']==1 and '"older_program_suppressed":false' in text('baseline-1.log')
assert obj('fixed-probe.json')['commands'][-1]['exit_code']==0 and '"older_program_suppressed":true' in text('fixed-probe-1.log')
assert obj('target-artifact.json')['sha256']==inventory['artifacts']['final-java21']
results={name.removesuffix('-result.json'):obj(name) for name in payload if '/' not in name and name.endswith('-result.json')}
assert set(results)=={'baseline-paper'}|{mode+'-'+kind for mode in ['fixed','debug','clone'] for kind in ['paper','folia']}
counts=dict(player_records=0,empty_records=0,editor_records=0,protocol_records=0,ecology_records=0,assembly_records=0,final_player_files=0,groups=0,organizations=0,signed_packages=0)
finals={};snapshots={};success_checks=0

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
   assert doc['metadata']['author']==owner and doc['metadata']['id']==saved['metadata']['id']
  if preview:
   if domain=='blueprint':assert editors.shape(draft)==preview
   else:assert editors.document(preview)==draft
  persisted=None
  for key,value in fields.items():
   if key!=domain+'-editor-checkpoint-v1':persisted=editors.document(value);assert persisted['metadata']['author']==owner
  state=dict(saved=saved,draft=draft,persisted=persisted,preview=preview,history=history);counts['editor_records']+=1
 elif domain=='laboratory':state=replay.replay(raw,owner)
 elif domain.startswith('protocol-'):state=protocol.checkpoint(raw);counts['protocol_records']+=1
 elif domain=='ecology':
  assert set(fields)=={'ecosystem-checkpoint-v4'};state=ecology.ecology(fields['ecosystem-checkpoint-v4']);assert state['world_id']=='eco-'+owner.replace('-','');counts['ecology_records']+=1
 elif domain=='assembly':
  encoded=fields['blueprint-assembly-checkpoint-v1'];assert sha(encoded[:-32])==encoded[-32:].hex();r=editors.Reader(encoded[:-32]);assert (r.number(),r.number(),r.identity())==(0x53474131,1,owner)
  doc=editors.document(r.text());progress=r.number();assert 0<=progress<=len(doc['components']);r.end();state=dict(document=doc,progress=progress);counts['assembly_records']+=1
 else:raise AssertionError(domain)
 return owner,domain,state

titles=['有限行为图编辑器','星舰蓝图编辑器','创世实验室','封闭生态实验室','协议芯片','竞技规则集编辑器','共享生态组','工厂组织名册']
for label,result in sorted(results.items()):
 prefix='runtime-'+label+'/';log=text(prefix+'server.log');commandlog=text(prefix+'commands.log');is_baseline=label=='baseline-paper';mode=label.split('-')[0]
 assert result['plugin_sha256']==inventory['baseline']['java21'] if is_baseline else result['plugin_sha256']==inventory['artifacts']['java21']
 assert obj(label+'-command.json')['exit_code']==0 and not result.get('error') and not result.get('cleanup_error')
 assert obj(prefix+'ops.json')==[] and 'allow-real-settlement: false' in text(prefix+'plugins/StarGenesis/config.yml')
 assert 'real-settlement=disabled' in log
 source={'baseline':'menu_request_smoke.mjs','fixed':'menu_request_smoke.mjs','debug':'program_debug_smoke.mjs','clone':'design_clone_smoke.mjs'}[mode]
 assert result['script_sha256']==sha(payload['source/scripts/'+source])
 for file,key in [('server.log','server_log_sha256'),('commands.log','command_log_sha256')]:
  if key in result:assert result[key]==sha(payload[prefix+file])
 failures={name for name,ok in result['checks'].items() if not ok}
 assert len(result['checks'])==({'debug':18,'clone':27}.get(mode,95))
 if is_baseline:
  expected={f'{direction}-{i}_{suffix}' for direction in ['forward','reverse'] for i in range(8) for suffix in ['older_suppressed_while_new_pending','final_is_newest']}
  expected|={'debug_second_stage_cannot_open_before_newer','debug_superseded_by_blueprint','program-export_older_suppressed_while_new_pending','program-export_final_is_newest','shared_mutation_does_not_refresh_over_pending','shared_mutation_preserves_newer_menu','factory_mutation_does_not_refresh_over_pending','factory_mutation_preserves_newer_menu'}
  assert failures==expected and len(failures)==40 and not result['passed']
 else:
  assert not failures and result['passed'];success_checks+=len(result['checks'])
 lives=result['lifecycles'];assert all(l['ready'] for l in lives)
 if mode in ['baseline','fixed']:assert len(lives)==1 and lives[0]['exit_code']==0 and lives[0]['signal'] is None
 else:assert len(lives)==2 and lives[0]['signal']=='SIGKILL' and lives[1]['exit_code']==0
 if mode in ['baseline','fixed']:
  assert result['lifecycle']=='finished'
  fixture=result['fixture'];assert fixture['compile_exit']==fixture['archive_exit']==0
  for name,digest in fixture['sources'].items():assert sha(payload['source/scripts/fixtures/menu-requests/'+name])==digest
  for name,row in result['fences'].items():
   encoded=base64.b64encode(row['title'].encode()).decode();assert f"SGMENUREQUEST FENCE {name} title={encoded} busy={row['busy']} owned=true" in log and row['owned']
  for direction in ['forward','reverse']:
   for i in range(8):
    token=f'{direction}-{i}';old,new=(i,(i+1)%8) if direction=='forward' else ((i+1)%8,i)
    first=result['fences'][token+'-first']['title'];last=result['fences'][token+'-last']['title']
    assert first==last==titles[old] if is_baseline else first=='Crafting' and last==titles[new]
    assert log.index(f'SGMENUREQUEST HELD {token}-old ')<log.index(f'SGMENUREQUEST RELEASED {token}-old\n')<log.index(f'SGMENUREQUEST FENCE {token}-first ')<log.index(f'SGMENUREQUEST RELEASED {token}-new\n')<log.index(f'SGMENUREQUEST FENCE {token}-last ')
  assert len(result['windows'])==30
  assert result['fences']['debug-old-done']['title']==('行为图单步调试器' if is_baseline else 'Crafting')
  for service in ['shared','factory']:assert result['fences'][service+'-mutation-done']['busy']=='false'
  assert 'Gate timed out' not in log and 'SGMENUREQUEST ERROR' not in log
 finals[label]={};snapshots[label]={}
 for name,raw in payload.items():
  if not name.startswith(prefix) or not name.endswith('.state'):continue
  owner,domain,state=decode(raw)
  if '/plugins/StarGenesis/player-state/' in name:
   assert name==prefix+'plugins/StarGenesis/player-state/'+owner+'/'+domain+'.state';counts['final_player_files']+=1;finals[label][(owner,domain)]=raw
  else:snapshots[label][name[len(prefix):]]=raw
 for name,digest in result.get('program_checkpoints',{}).items():assert sha(payload[prefix+'program-checkpoints/'+name+'.state'])==digest
 for name,value in result.get('checkpoints',{}).items():assert sha(payload[prefix+'checkpoints/'+name+'.state'])==(value if isinstance(value,str) else value['sha256'])
 for name,raw in payload.items():
  if not name.startswith(prefix+'plugins/StarGenesis/'):continue
  if name.endswith('factory-organization-v1.checkpoint'):
   assert sha(raw[:-32])==raw[-32:].hex();r=editors.Reader(raw[:-32]);assert (r.number(),r.number(),r.text())==(0x53474F52,1,'request-test')
   owner=r.identity();n=r.number();members=[r.identity() for _ in range(n)];r.end();assert owner==result['owners'][0] and set(members)==set(result['owners']);counts['organizations']+=1
  elif name.endswith('.eco'):
   assert sha(raw[:-32])==raw[-32:].hex();r=editors.Reader(raw[:-32]);assert (r.number(),r.number())==(0x53474547,1)
   identity=r.identity();owner=r.identity();members=[r.identity() for _ in range(r.number('B'))];state=ecology.ecology(r.take(r.number()));r.end()
   assert Path(name).stem==identity and owner==result['owners'][0] and members==[owner] and state['tick']==0;counts['groups']+=1
 if mode=='debug':
  for name,tick in [('applied',1),('advanced',2),('before-crash',2),('recovered-applied',3)]:
   raw=payload[prefix+'checkpoints/'+name+'.state'];assert replay.replay(raw,result['owners'][0],tick)['inventory']==tick
  assert payload[prefix+'checkpoints/advanced.state']==payload[prefix+'checkpoints/before-crash.state']
 if mode=='clone':
  publisher=obj(prefix+'fixtures/publisher.json');sources={};states={}
  for domain,digest in result['fixtures'].items():
   raw=payload[prefix+'fixtures/'+domain+'.sgdesign'];assert sha(raw)==digest
   sources[domain]=clones.package(raw,publisher);counts['signed_packages']+=1
  owner=result['owners'][0]
  for name,meta in result['checkpoints'].items():
   if meta['domain'] in ['program','blueprint']:states[name]=clones.editor(protocol.record(payload[prefix+'checkpoints/'+name+'.state'])[2],owner,meta['domain'])
  for domain in ['program','blueprint']:
   initial,cloned,saved=(states[stage+'-'+domain] for stage in ['initial','cloned','saved'])
   assert initial['saved']==initial['draft']==initial['persisted'] and cloned['persisted']==initial['persisted']
   clones.verify_clone(cloned['draft'],sources[domain],owner,domain)
   assert saved['persisted']==saved['draft']==cloned['draft']
  assert payload[prefix+'checkpoints/cloned-program.state']==payload[prefix+'checkpoints/recovered-program.state']
  assert payload[prefix+'checkpoints/saved-blueprint.state']==payload[prefix+'checkpoints/recovered-blueprint.state']
for mode in ['fixed','debug','clone']:
 assert finals[mode+'-paper']==finals[mode+'-folia'],mode
 assert snapshots[mode+'-paper']==snapshots[mode+'-folia'],mode
processes=obj('processes.json');assert processes['all_exited'] and not processes['live_recorded_pids']
assert not obj('secret-scan.json')['private_key_files']
print(json.dumps(dict(passed=True,base_commit=inventory['base_commit'],payload_files=len(payload),full_junit_tests_per_jdk=1475,junit_suites=142,new_java_tests=14,focused_tests=95,python_tests=32,node_helper_tests=4,runtime_checks=success_checks,menu_checks_per_platform=95,debug_checks_per_platform=18,clone_checks_per_platform=27,baseline_checks=95,baseline_failed_checks=40,decoded=counts,grid_hashes=replay.grid_hashes,replayed_frames=replay.frames_verified,document_hashes=editors.COUNTS['documents']+clones.HASHES,recorded_pids_exited=len(processes['pids']),artifacts=inventory['artifacts'],goal_complete=False),ensure_ascii=False,indent=2))
