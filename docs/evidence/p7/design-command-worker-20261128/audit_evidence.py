"""Portable independent source, test, signature, record and lifecycle audit; no Java production codec."""
import hashlib,importlib,io,json,re,sys,tarfile,tempfile,xml.etree.ElementTree as ET
from pathlib import Path
sys.dont_write_bytecode=True
base=Path(sys.argv[1]).resolve();sys.path.insert(0,str(base))
import protocol_review as protocol
import review_editors as editors
import review_worker as worker
import review_clones as clones
import review_grid as grid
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
def suites(name):
 with tarfile.open(fileobj=io.BytesIO(payload[name])) as archive:
  rows=[ET.fromstring(archive.extractfile(m).read()) for m in archive.getmembers() if m.isfile() and Path(m.name).name.startswith('TEST-') and m.name.endswith('.xml')]
 return {key:sum(int(s.get(key,0)) for s in rows) for key in ['tests','failures','errors','skipped']},len(rows)
for stage,count in [('',1457),('verified-',1461)]:
 for jdk in ['java21','java25']:
  folder=stage+jdk;totals,n=suites(folder+'/reports.tar.gz')
  assert totals==dict(tests=count,failures=0,errors=0,skipped=0) and n==141,(folder,totals,n)
  assert obj(folder+'/build.json')==dict(junit=dict(totals,suites=n),plugin_sha256=inventory['artifacts' if stage else 'initial'][jdk])
assert suites('final-java21/reports.tar.gz')==(dict(tests=1461,failures=1,errors=0,skipped=0),141)
assert 'localInitialCommandHoldsSharedAdmissionThroughResultAndCloseSuppressesLateReply:226' in text('final-java21/verify.log')
assert obj('clone-denial-before-command.json')['exit_code']==1 and 'Tests run: 34, Failures: 4, Errors: 0' in text('clone-denial-before.log')
assert obj('clone-denial-after-command.json')['exit_code']==0 and 'Tests run: 43, Failures: 0, Errors: 0' in text('clone-denial-after.log')
assert obj('arena-callback-barrier-command.json')['exit_code']==0 and 'Tests run: 20, Failures: 0, Errors: 0' in text('arena-callback-barrier.log')
for name in ['focused-01','focused-02','support','syntax-final']:assert obj(name+'-command.json')['exit_code']==0
assert 'Ran 32 tests' in text('support.log') and '# tests 4\n' in text('support.log') and '# fail 0\n' in text('support.log')
for stage in ['','final-','verified-']:
 for p,h in obj(stage+'source-hashes.json').items():assert sha(payload[stage+'source/'+p])==h
assert len(obj('source-hashes.json'))==len(obj('verified-source-hashes.json'))==397
changes={p for p,h in obj('verified-source-hashes.json').items() if h!=obj('source-hashes.json')[p]}
assert changes=={'stargenesis-paper/src/'+folder+'/java/dev/stargenesis/paper/'+name+'.java' for folder,names in [('main',['ProgramPlayerStore','BlueprintPlayerStore']),('test',['ProgramPlayerStoreTest','BlueprintPlayerStoreTest','ArenaRelayOutboxWorkerTest'])] for name in names}
for jdk in ['java21','java25']:
 diff=obj('verified-jar-diff.json')[jdk];assert not diff['removed']
 allowed=tuple('dev/stargenesis/paper/'+n for n in ['ProgramPlayerStore','BlueprintPlayerStore'])
 assert diff['added'] and all(n.startswith(allowed) for n in diff['added']+diff['changed'])
for name,source in obj('reviewer-origins.json').items():assert sha((base/name).read_bytes())==source['sha256']

results={name.removesuffix('-result.json'):obj(name) for name in payload if '/' not in name and name.endswith('-result.json')}
expected={'baseline-paper','baseline-sealed-paper','baseline-boundaries-paper','fixed-paper','fixed-boundaries-paper','library-paper'}|{mode+'-'+kind for mode in ['fixed-markers','archive','candidates-final','export-final','collaboration-final'] for kind in ['paper','folia']}
expected.update(['library-joined-folia','library-final-paper','library-final-folia'])
assert set(results)==expected,set(results)^expected
counts=dict(final_files=0,player_records=0,empty_records=0,protocol=0,editor=0,laboratory=0,assembly=0)

def decode(raw):
 owner,domain,fields=protocol.record(raw);counts['player_records']+=1
 if not fields:counts['empty_records']+=1;return owner,domain
 if domain=='protocol-chips':protocol.checkpoint(raw);counts['protocol']+=1
 elif domain in ['program','blueprint','arena']:
  encoded=fields[domain+'-editor-checkpoint-v1'];r=editors.Reader(encoded);magic=r.number()
  if domain=='blueprint':assert magic==0x53474531 and r.text()==owner;n=r.number()
  else:
   assert magic==(0x53475031 if domain=='program' else 0x53474131) and r.number()==1 and r.identity()==owner;n=r.number()
   if domain=='program':assert 0<=r.number()<24
  assert 0<=n<=32
  saved,draft=editors.document(r.text()),editors.document(r.text());flag=r.number('B');assert flag in [0,1]
  preview=r.text() if flag else None;history=[editors.document(r.text()) for _ in range(n)];r.end()
  for doc in [saved,draft,*history]:
   m=doc['metadata'];assert m['author']==saved['metadata']['author'] and m['id']==saved['metadata']['id']
   assert owner==m['author'] or owner in saved['metadata']['permissions']['editors']
  if preview:
   if domain=='blueprint':assert editors.shape(draft)==preview
   else:assert editors.document(preview)==draft
  for key,encoded in fields.items():
   if key!=domain+'-editor-checkpoint-v1':editors.document(encoded)
  counts['editor']+=1
 elif domain=='laboratory':
  r=grid.Reader(fields['laboratory-checkpoint-v1']);assert (r.integer(),r.integer())==(0x53475250,1)
  grid.grid(r.take(r.integer()),owner);current=grid.grid(r.take(r.integer()),owner);clones.laboratory(fields,owner,current['tick']);counts['laboratory']+=1
 elif domain=='assembly':
  raw=fields['blueprint-assembly-checkpoint-v1'];assert sha(raw[:-32])==raw[-32:].hex();r=editors.Reader(raw[:-32]);assert (r.number(),r.number(),r.identity())==(0x53474131,1,owner)
  doc=editors.document(r.text());assert 0<=r.number()<=len(doc['components']);r.end();counts['assembly']+=1
 else:raise AssertionError(domain)
 return owner,domain

reviews={};finals={};worker_values={}
with tempfile.TemporaryDirectory(prefix='sg-design-command-audit-') as temporary:
 temp=Path(temporary)
 for label,result in sorted(results.items()):
  prefix='runtime-'+label+'/';folder=temp/label;folder.mkdir();mode=label.split('-')[0];baseline=mode=='baseline'
  artifact_set='baseline' if baseline else 'artifacts' if ('-final-' in label or '-joined-' in label) else 'initial'
  assert result['plugin_sha256']==inventory[artifact_set]['java21'],label
  for name,raw in payload.items():
   if name.startswith(prefix):
    target=folder/name[len(prefix):];target.parent.mkdir(parents=True,exist_ok=True);target.write_bytes(raw)
  for filename,key in [('server.log','server_log_sha256'),('commands.log','command_log_sha256')]:
   if key in result:
    encoded=(folder/filename).read_bytes()
    if label=='fixed-boundaries-paper' and filename=='commands.log':
     # Failed prefix-label probe exited before its sleeping command coroutine appended this one line.
     suffix=('SgDsAdmin > /genesis arena decision '+result['signatures']['arena-a']['hash']+'\n').encode()
     assert encoded.endswith(suffix) and sha(encoded[:-len(suffix)])==result[key]
    else:assert sha(encoded)==result[key],(label,filename)
  source_versions=[raw for name,raw in payload.items() if name.endswith('.mjs')]
  assert result['script_sha256'] in {sha(raw) for raw in source_versions},label
  assert 'allow-real-settlement: false' in (folder/'plugins/StarGenesis/config.yml').read_text()
  assert not result.get('cleanup_error'),label
  if result.get('lifecycles'):assert 'real-settlement=disabled' in (folder/'server.log').read_text()
  for life in result.get('lifecycles',[]):assert life['exit_code']==0 or life['signal']=='SIGKILL',(label,life)
  failures=[k for k,v in result['checks'].items() if not v]
  if label in ['baseline-paper','baseline-sealed-paper','fixed-paper','fixed-boundaries-paper','library-paper','library-final-folia']:
   assert result.get('error') and not result['passed'] and obj(label+'-command.json')['exit_code']==1
   expected_error={'baseline-paper':'New document hash must be empty','baseline-sealed-paper':'release-publish_no_early_commit','fixed-paper':'release-publish_no_early_commit','fixed-boundaries-paper':'review-decision_storage_on_worker','library-paper':'read-only hidden-clone-denied','library-final-folia':'read-only empty-blueprints'}[label]
   assert expected_error in result['error']
  elif label=='baseline-boundaries-paper':
   assert result['lifecycle']=='completed' and not result['passed'] and len(result['checks'])==110 and len(failures)==63
   assert set(failures)=={s+'_'+c for s in worker.STAGES for c in ['storage_on_worker','heartbeat_before_release','entity_before_release']}
  else:assert result['lifecycle']=='completed' and result['passed'] and not failures and not result.get('error'),label
  finals[label]={}
  for p in folder.rglob('*.state'):
   raw=p.read_bytes();owner,domain=decode(raw)
   if p.is_relative_to(folder/'plugins/StarGenesis/player-state'):
    assert p==folder/'plugins/StarGenesis/player-state'/owner/(domain+'.state');finals[label][(owner,domain)]=raw;counts['final_files']+=1
  for name,row in result.get('checkpoints',{}).items():
   assert sha((folder/'checkpoints'/(name+'.state')).read_bytes())==row['sha256']
  if mode in ['fixed','baseline']:
   fixture=result['fixture'];assert fixture['compile_exit']==fixture['archive_exit']==0
   for name,digest in fixture['sources'].items():assert sha(payload['source/scripts/fixtures/design-command-worker/'+name])==digest
   report,docs,decisions=worker.review(folder,result);reviews[label]=report
   if label.startswith('fixed-markers'):worker_values[label]=(docs,decisions);assert len(result['checks'])==127 and len(result['lifecycles'])==2
  elif mode=='archive':
   reviews[label]=importlib.import_module('review_archive').review(folder,result)
  elif result['passed'] and mode in ['library','candidates','export','collaboration']:
   module=importlib.import_module('review_'+mode);root=temp/(mode+'-review');kind=label.rsplit('-',1)[-1];dest=root/kind;dest.mkdir(parents=True)
   if mode=='library':module.base=root
   else:module.ROOT=root
   for name,raw in payload.items():
    if not name.startswith(prefix):continue
    relative=name[len(prefix):]
    if relative.startswith('plugins/StarGenesis/'):relative=relative[len('plugins/StarGenesis/'):]
    target=dest/relative;target.parent.mkdir(parents=True,exist_ok=True);target.write_bytes(raw)
   for name in ['arena_ruleset-v2.json','arena_ruleset.json']:
    rel='source/stargenesis-design/src/main/resources/examples/'+name;target=root/rel;target.parent.mkdir(parents=True,exist_ok=True);target.write_bytes(payload[rel])
   (dest/'result.json').write_bytes(payload[label+'-result.json'])
   script={'library':'design_library_smoke.mjs','candidates':'arena_candidates_smoke.mjs','export':'arena_export_smoke.mjs','collaboration':'arena_collaboration_smoke.mjs'}[mode]
   (dest/'runtime-script.mjs').write_bytes(next(raw for name,raw in payload.items() if name.endswith('/'+script) and sha(raw)==result['script_sha256']))
   values=module.review(kind);reviews[label]=values[0]
   worker_values.setdefault(mode,{})[kind]=values[1:]
 # The rejected clone changed exactly one empty migration marker in the failed pre-fix run.
 failed=results['library-paper'];before={name:row['sha256'] for name,row in failed['queries']['trust-directory-read-denied-repaired']['after'].items()}
 prefix='runtime-library-paper/plugins/StarGenesis/'
 actual={name[len(prefix):]:sha(raw) for name,raw in payload.items() if name.startswith(prefix) and name[len(prefix):].split('/')[0] in ['design-library','design-trust','player-state']}
 empty='player-state/2232a02e-ff9a-33c8-be94-05fb494a4ef7/program.state'
 assert set(actual)-set(before)=={empty};actual.pop(empty);assert actual==before
 # First denial was an empty migration marker, not a leaked or copied private design.
 assert counts['empty_records']>=1
 raw=finals['library-paper'][('2232a02e-ff9a-33c8-be94-05fb494a4ef7','program')];assert protocol.record(raw)[2]=={}
 assert worker_values['fixed-markers-paper']==worker_values['fixed-markers-folia']
 for mode in ['library','candidates','export','collaboration']:assert worker_values[mode]['paper']==worker_values[mode]['folia'],mode
 for mode in ['fixed-markers','archive','candidates-final','export-final','collaboration-final']:assert finals[mode+'-paper']==finals[mode+'-folia'],mode
assert finals['library-final-paper']==finals['library-joined-folia']
processes=obj('processes.json');assert processes['all_exited'] and not processes['live_recorded_pids']
assert not obj('secret-scan.json')['private_key_files']
assert obj('verified-target-artifact.json')['sha256']==inventory['artifacts']['java21']
print(json.dumps(dict(passed=True,base_commit=inventory['base_commit'],payload_files=len(payload),junit_tests_per_jdk=1461,junit_suites=141,new_java_tests=15,python_tests=32,node_helper_tests=4,
 runtime_checks=sum(len(r['checks']) for r in results.values() if r['passed']),checks_by_run={k:len(r['checks']) for k,r in results.items()},baseline_failed_checks=63,
 decoded=counts,semantic_reviews=reviews,recorded_pids_exited=len(processes['pids']),initial_artifacts=inventory['initial'],artifacts=inventory['artifacts'],goal_complete=False),ensure_ascii=False,indent=2))
