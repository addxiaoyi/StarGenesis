"""Portable independent audit of serialized arena editing and reviewed exports; no production codecs."""
import hashlib,importlib,io,json,sys,tarfile,tempfile,xml.etree.ElementTree as ET
from pathlib import Path
sys.dont_write_bytecode=True
base=Path(sys.argv[1]).resolve();sys.path.insert(0,str(base))
import protocol_review as protocol
import review_editors as editors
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
 assert totals==dict(tests=1446,failures=0,errors=0,skipped=0) and len(suites)==140
 assert obj(jdk+'/build.json')==dict(junit=dict(totals,suites=140),plugin_sha256=inventory['artifacts'][jdk])
 diff=obj('jar-diff.json')[jdk];assert not diff['removed']
 assert diff['added'] and all(n.startswith('dev/stargenesis/paper/ArenaPlayerStore') for n in diff['added'])
 allowed=tuple('dev/stargenesis/paper/'+n for n in ['ArenaRulesetMenu','DesignExportMenu','StarGenesisPlugin'])
 assert all(n.startswith(allowed) for n in diff['changed']),diff['changed']
assert all(r['exit_code']==0 for r in obj('build-commands.json'))
assert obj('focused-01-command.json')['exit_code']==1 and 'class Metric' in text('focused-01.log')
assert obj('focused-02-command.json')['exit_code']==1 and 'Failures: 4' in text('focused-02.log')
assert obj('focused-03-command.json')['exit_code']==0 and 'Tests run: 76, Failures: 0, Errors: 0, Skipped: 0' in text('focused-03.log')
assert 'Tests run: 6, Failures: 0, Errors: 0, Skipped: 0' in text('focused-03.log')
assert 'Ran 32 tests' in text('support.log') and '# tests 4\n' in text('support.log') and '# fail 0\n' in text('support.log')
assert obj('support-command.json')['exit_code']==0
for p,h in obj('source-hashes.json').items():assert sha(payload['source/'+p])==h
stages=['open-read','width-write','preview-write','save-write','map-read','map-write','spawn-write','grant-write','publish-read','clone-read','clone-write','export-read','export-confirm-read','reset-write']
counts=dict(arena=0,protocol=0,final_files=0,published_documents=0,pending_submissions=0,exports=0)
results={};records={};states={};finals={};candidates={}

def decode(raw):
 owner,domain,fields=protocol.record(raw)
 if domain=='protocol-chips':counts['protocol']+=1;return protocol.checkpoint(raw)
 assert domain=='arena',domain
 counts['arena']+=1
 encoded=fields['arena-editor-checkpoint-v1'];assert len(encoded)<=1048576
 r=editors.Reader(encoded);assert (r.number(),r.number(),r.identity())==(0x53474131,1,owner)
 n=r.number();assert 0<=n<=32
 saved,draft=editors.document(r.text()),editors.document(r.text())
 flag=r.number('B');assert flag in [0,1];preview=editors.document(r.text()) if flag else None
 history=[editors.document(r.text()) for _ in range(n)];r.end()
 persisted=editors.document(fields['arena-ruleset-saved-v1']) if 'arena-ruleset-saved-v1' in fields else None
 assert set(fields)<={'arena-editor-checkpoint-v1','arena-ruleset-saved-v1'}
 for doc in [saved,draft,*history]:
  meta=doc['metadata'];assert doc['kind']=='ARENA_RULESET'
  assert meta['author']==saved['metadata']['author'] and meta['id']==saved['metadata']['id']
  assert owner==meta['author'] or owner in saved['metadata']['permissions']['editors']
 if persisted:assert persisted['kind']=='ARENA_RULESET'
 if preview:assert preview==draft
 return dict(owner=owner,saved=saved,draft=draft,history=history,preview=preview,persisted=persisted)

def submission(raw):
 assert sha(raw[:-32])==raw[-32:].hex();r=editors.Reader(raw[:-32])
 assert (r.number(),r.number())==(0x53475231,3)
 actor=r.identity();fingerprint=r.text(True);assert fingerprint=='' or len(fingerprint)==64
 assert r.number('q')>0
 doc=editors.document(r.text());r.end();counts['pending_submissions']+=1
 assert actor==doc['metadata']['author'] or actor in doc['metadata']['permissions']['editors']
 return doc

scripts={m:'arena_'+m+'_smoke.mjs' for m in ['collaboration','grants','clone','export','spawns']}
scripts.update(baseline='arena_player_worker_smoke.mjs',fixed='arena_player_worker_smoke.mjs',interactions='arena_editor_interactions_smoke.mjs')
for name in sorted(payload):
 if '/' in name or not name.endswith('-result.json'):continue
 label=name.removesuffix('-result.json');result=obj(name);results[label]=result
 mode,kind=label.rsplit('-',1);baseline=mode=='baseline';prefix='runtime-'+label+'/'
 assert result['plugin_sha256']==inventory['baseline' if baseline else 'artifacts']['java21']
 assert result['script_sha256']==sha(payload['source/scripts/'+scripts[mode]])
 for file,key in [('server.log','server_log_sha256'),('commands.log','command_log_sha256')]:assert sha(payload[prefix+file])==result[key]
 assert obj(label+'-command.json')['exit_code']==0
 assert 'allow-real-settlement: false' in text(prefix+'plugins/StarGenesis/config.yml') and 'real-settlement=disabled' in text(prefix+'server.log')
 assert not result.get('cleanup_error') and not result.get('error'),label
 failures=[key for key,value in result['checks'].items() if not value]
 if baseline:
  assert result['lifecycle']=='completed' and not result['passed'] and len(result['checks'])==62
  assert set(failures)=={stage+'_'+check for stage in stages for check in ['storage_on_worker','global_heartbeat_before_release','player_heartbeat_before_release']}
 else:assert result['lifecycle']=='completed' and result['passed'] and not failures,label
 lives=result['lifecycles'];assert all(r['ready'] for r in lives)
 if mode in ['baseline','fixed']:
  assert obj(prefix+'ops.json')==[]
  assert len(lives)==(1 if baseline else 3) and all(r['exit_code']==0 and r['signal'] is None for r in lives)
  fixture=result['fixture'];assert fixture['compile_exit']==fixture['archive_exit']==0
  for file,digest in fixture['sources'].items():assert sha(payload['source/scripts/fixtures/arena-player-worker/'+file])==digest
 else:
  assert len(lives)==2 and all(r['signal']=='SIGKILL' for r in lives[:-1]) and lives[-1]['exit_code']==0,label
 records[label]={};states[label]={};finals[label]={};candidates[label]={}
 for key,row in result['checkpoints'].items():
  raw=payload[prefix+'checkpoints/'+key+'.state'];assert sha(raw)==row['sha256']
  owner,domain,fields=protocol.record(raw);assert (owner,domain)==(row['owner'],row['domain'])
  records[label][key]=raw;states[label][key]=decode(raw)
 for file,raw in payload.items():
  if file.startswith(prefix+'plugins/StarGenesis/published-designs/') and file.endswith('.json'):
   doc=editors.document(raw);m=doc['metadata'];counts['published_documents']+=1
   assert file==prefix+'plugins/StarGenesis/published-designs/'+sha(m['id']['value'].encode())+'/'+m['version']+'-'+m['hash']+'.json'
  if file.startswith(prefix+'plugins/StarGenesis/design-exports/') and file.endswith('.json'):
   doc=editors.document(raw);counts['exports']+=1
   assert raw==json.dumps(doc,ensure_ascii=False,sort_keys=True,separators=(',',':')).encode()
   assert Path(file).name==doc['metadata']['author']+'-arena_ruleset-'+doc['metadata']['hash']+'.json'
  if file.startswith(prefix+'plugins/StarGenesis/arena-reviews/pending/') and file.endswith('.submission'):
   doc=submission(raw);digest=doc['metadata']['hash'];assert Path(file).name==digest+'.submission';candidates[label][digest]=doc
  if not file.startswith(prefix+'plugins/StarGenesis/player-state/') or not file.endswith('.state'):continue
  owner,domain,fields=protocol.record(raw);assert file==prefix+'plugins/StarGenesis/player-state/'+owner+'/'+domain+'.state'
  key=(owner,domain);assert key not in finals[label];finals[label][key]=raw;counts['final_files']+=1;decode(raw)
  snapshots=[k for k,v in records[label].items() if protocol.record(v)[:2]==(owner,domain)]
  if snapshots:assert raw==records[label][snapshots[-1]],(label,key,snapshots[-1])
 raw=records[label];v=states[label]
 if mode in ['baseline','fixed']:
  log=text(prefix+'server.log')
  for stage in stages:
   release=log.index('SGARENAPLAYER RELEASED '+stage);assert log.index('SGARENAPLAYER HELD '+stage)<release
   for marker in ['HEARTBEAT','ENTITY']:assert (log.index('SGARENAPLAYER '+marker+' '+stage)<release)==(not baseline)
   if not baseline:assert 'SGARENAPLAYER HELD '+stage+' global=false thread=StarGenesis-arena-player-storage' in log
  assert raw['initial']==raw['after_read'] and raw['peer_initial']==raw['peer_final']
  assert v['initial']['persisted'] is None and v['after_width']['draft']['width']==17
  assert v['after_preview']['preview']==v['after_width']['draft']
  assert v['after_save']['draft']==v['after_save']['persisted']
  assert dict(x=6,y=7) in v['after_map']['draft']['layout']['obstacles']
  assert v['after_spawn']['draft']['layout']['teams'][0]['spawns'][0]==dict(x=1,y=0)
  assert v['after_grant']['draft']==v['after_grant']['persisted'] and v['after_grant']['persisted']['metadata']['permissions']['editors']==[result['owners'][1]]
  assert raw['after_grant']==raw['after_publish']==raw['before_clone']
  assert v['after_clone']['persisted']==v['after_grant']['persisted'] and v['after_clone']['draft']['width']==16
  assert raw['after_clone']==raw['before_export']==raw['after_export']
  assert v['after_reset']['persisted']==v['after_grant']['persisted'] and v['after_reset']['draft']['width']==16
  exports=[editors.document(data) for file,data in payload.items() if file.startswith(prefix+'plugins/StarGenesis/design-exports/') and file.endswith('.json')]
  assert len(exports)==1 and {k:x for k,x in exports[0].items() if k!='metadata'}=={k:x for k,x in v['after_grant']['persisted'].items() if k!='metadata'}
  assert list(candidates[label].values())==[v['after_grant']['persisted']]
  if not baseline:
   assert raw['stale_refreshed']==raw['after_grant']
   for key,width in [('closed_edit',18),('before_expiry',18),('after_expiry',19),('after_disconnect',20),('after_shutdown',21),('recovered',21),('after_restart_edit',22),('final_arena',22)]:assert v[key]['draft']['width']==width
   assert raw['after_shutdown']==raw['recovered']
   assert 'delay_ms=31500' in log and '超过 30 秒' in text(prefix+'commands.log')
   assert log.index('SGARENAPLAYER RELEASED shutdown')<log.index('StarGenesis stopped cleanly',log.index('SGARENAPLAYER HELD shutdown'))
 if mode=='interactions':
  assert obj(prefix+'ops.json')==[] and len(result['checks'])==31
  assert len(result['view_actions'])==44 and all(a['before']==a['after'] for a in result['view_actions'])
  assert len(result['mutation_failures'])==7
  assert all(f['before']==f['after'] and f['view']==f['after_view'] for f in result['mutation_failures'])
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
  expected={v[key]['saved']['metadata']['hash']:v[key]['saved'] for key in ['saved-before-review-retry','second-review-submitted','saved-before-crash']}
  assert candidates[label]==expected
  for filename,row in result['queue_snapshots']['final'].items():
   encoded=payload[prefix+'checkpoints/'+filename]
   assert sha(encoded)==row['sha256'] and encoded==payload[prefix+'plugins/StarGenesis/arena-reviews/pending/'+filename]

# Reuse independent semantic/signature reviewers for the established regression scenarios.
reviews={}
with tempfile.TemporaryDirectory(prefix='sg-arena-audit-') as temporary:
 temp=Path(temporary)
 for mode in ['collaboration','grants','clone','export','spawns']:
  module=importlib.import_module('review_'+mode);module.ROOT=temp/mode
  for name in ['arena_ruleset-v2.json','arena_ruleset.json']:
   relative='source/stargenesis-design/src/main/resources/examples/'+name
   target=module.ROOT/relative;target.parent.mkdir(parents=True,exist_ok=True);target.write_bytes(payload[relative])
  reviews[mode]={};values={}
  for kind in ['paper','folia']:
   label=mode+'-'+kind;prefix='runtime-'+label+'/';folder=module.ROOT/kind;folder.mkdir()
   for name,data in payload.items():
    if not name.startswith(prefix):continue
    relative=name[len(prefix):]
    if relative.startswith('plugins/StarGenesis/'):
     relative=relative[len('plugins/StarGenesis/'):]
    target=folder/relative;target.parent.mkdir(parents=True,exist_ok=True);target.write_bytes(data)
   (folder/'result.json').write_bytes(payload[label+'-result.json'])
   (folder/'runtime-script.mjs').write_bytes(payload['source/scripts/'+scripts[mode]])
   value=module.review(kind);reviews[mode][kind]=value[0];values[kind]=value[1:]
  assert values['paper']==values['folia'],mode
assert set(results)=={'baseline-paper'}|{mode+'-'+kind for mode in ['fixed','interactions','collaboration','grants','clone','export','spawns'] for kind in ['paper','folia']}
for mode in ['fixed','interactions','collaboration','grants','clone','export','spawns']:
 assert records[mode+'-paper']==records[mode+'-folia'],mode
 assert finals[mode+'-paper']==finals[mode+'-folia'],mode
for key,raw in records['baseline-paper'].items():
 if key!='final_arena':assert records['fixed-paper'][key]==raw,key
processes=obj('processes.json');assert processes['all_exited'] and not processes['live_recorded_pids']
assert not obj('secret-scan.json')['private_key_files']
assert obj('target-artifact.json')['sha256']==inventory['artifacts']['java21']
print(json.dumps(dict(passed=True,base_commit=inventory['base_commit'],payload_files=len(payload),junit_tests_per_jdk=1446,junit_suites=140,new_java_tests=18,focused_tests=82,python_tests=32,node_helper_tests=4,
 runtime_checks=sum(len(r['checks']) for k,r in results.items() if k!='baseline-paper'),checks_by_run={k:len(r['checks']) for k,r in results.items()},baseline_failed_checks=42,
 decoded=counts,document_hashes=editors.COUNTS['documents'],semantic_reviews=reviews,
 recorded_pids_exited=len(processes['pids']),artifacts=inventory['artifacts'],goal_complete=False),ensure_ascii=False,indent=2))
