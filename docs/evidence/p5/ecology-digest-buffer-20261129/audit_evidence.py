"""Portable independent review of ecology state bytes, conservation, allocation and runtime."""
import hashlib,json,math,statistics,sys,tarfile,tempfile,xml.etree.ElementTree as ET
from pathlib import Path
sys.dont_write_bytecode=True;base=Path(sys.argv[1]).resolve();sha=lambda raw:hashlib.sha256(raw).hexdigest();read=lambda name:json.loads((base/name).read_text())
manifest=read('manifest.json');assert set(manifest)=={str(p.relative_to(base)) for p in base.rglob('*') if p.is_file()}-{'manifest.json'}
for name,digest in manifest.items():
 path=base/name;assert not path.is_symlink() and path.resolve().is_relative_to(base) and sha(path.read_bytes())==digest,name

def unpack(name):
 with tarfile.open(base/name) as tar:
  members=[m for m in tar.getmembers() if not m.isdir()];assert all(m.isfile() and not m.name.startswith('/') and '..' not in Path(m.name).parts for m in members)
  assert len({m.name for m in members})==len(members);return {m.name:tar.extractfile(m).read() for m in members}
old,new=unpack('baseline-source.tar.gz'),unpack('source.tar.gz')
assert {n:sha(v) for n,v in old.items()}==read('baseline-source-hashes.json') and {n:sha(v) for n,v in new.items()}==read('source-hashes.json')
assert len(old)==412 and len(new)==421
assert not set(old)-set(new)
assert {n for n in old if old[n]!=new[n]}=={'stargenesis-sim/src/main/java/dev/stargenesis/sim/EcologyWorld.java'}
added=set(new)-set(old);assert len(added)==9
assert added=={'stargenesis-sim/src/test/java/dev/stargenesis/sim/EcologyStateHashTest.java'}|{'stargenesis-sim/src/test/resources/ecology-hash/'+name+suffix+'.checkpoint' for name in ['boundary-22','boundary-23','boundary-24','max-network'] for suffix in ['','-next']}
assert old['stargenesis-sim/src/main/java/dev/stargenesis/sim/EcologyWorld.java']==(base/'baseline-EcologyWorld.java').read_bytes()
artifacts=read('artifacts.json');hypothesis=read('plan.json');cls='dev/stargenesis/sim/EcologyWorld.class'
assert hypothesis['baseline_sha256']==artifacts['baseline']['sha256'] and hypothesis['source_sha256']==sha((base/'baseline-EcologyWorld.java').read_bytes())
assert hypothesis['profile_projection_sha256']==sha((base/'profile-reference-projection.json').read_bytes())
reference=read('profile-reference-artifacts.json')
assert hypothesis['ecology_class_sha256']==artifacts['baseline']['entries'][cls]==reference['baseline']['entries'][cls]==reference['java21']['entries'][cls]
selected=[r for r in read('profile-reference-projection.json') if 'dev/stargenesis/sim/EcologyWorld.stateHashInternal' in r['stack']]
assert selected==read('profile-extract.json')==read('profile-reviewed-samples.json')
assert sum(r['weight'] for r in selected)==hypothesis['sampled_estimated_weight_bytes']==16741432
for label in ['java21','java25']:
 suites=[ET.fromstring(raw) for name,raw in unpack(label+'-reports.tar.gz').items() if Path(name).name.startswith('TEST-') and name.endswith('.xml')]
 counts={key:sum(int(s.get(key,0)) for s in suites) for key in ['tests','failures','errors','skipped']};counts['suites']=len(suites)
 assert counts==read(label+'-build.json')['junit']==dict(tests=1551,failures=0,errors=0,skipped=0,suites=148)
 assert read(label+'-build.json')['plugin_sha256']==artifacts[label]['sha256'] and read(label+'-verify-command.json')['exit_code']==0
 prior,current=artifacts['baseline']['entries'],artifacts[label]['entries'];comparison=dict(added=sorted(current.keys()-prior.keys()),removed=sorted(prior.keys()-current.keys()),changed=sorted(n for n in prior.keys()&current.keys() if prior[n]!=current[n]))
 assert comparison==read('artifact-comparison.json')[label]
 if label=='java21':
  assert comparison['added']==['dev/stargenesis/sim/EcologyWorld$StateHashOutput.class'] and not comparison['removed'] and all(n.startswith('dev/stargenesis/sim/EcologyWorld') for n in comparison['changed'])
for suffix,values in read('ecology-signatures.json').items():
 assert values['baseline']==values['java21']
 for label in ['baseline','java21']:assert sha((base/(label+'-ecology-'+suffix.lstrip('$')+'.log')).read_bytes())==values[label]
assert read('target-artifact.json')['sha256']==artifacts['java21']['sha256']
plan=read('measurement-plan.json');assert plan['order']==[['baseline','java21'],['java21','baseline'],['baseline','java21']]
assert plan['inputs']==['personal-history','full-population','max-network'] and plan['warmup_ms']==3000 and plan['sample_ms']==1000 and plan['rounds']==5
assert plan['artifacts']=={k:artifacts[k]['sha256'] for k in ['baseline','java21']}
assert plan['probe_sha256']==sha((base/'EcologyDigestProbe.java').read_bytes())
assert read('measurement-state.json')['lifecycle']=='completed' and len(read('measurement-state.json')['completed'])==18
runs=[];timeline=[]
for pair,labels in enumerate(plan['order']):
 for name in plan['inputs']:
  for label in labels:
   key=f'pair-{pair}-{name}-{label}';command=read(key+'-command.json');assert command['exit_code']==0;timeline.append(command)
   rows=[json.loads(line) for line in (base/(key+'.log')).read_text().splitlines()];header,samples=rows[0],rows[1:]
   assert header['input_sha256']==plan['input_hashes'][name] and header['warmup_ms']==3000 and header['sample_ms']==1000 and header['rounds']==5
   operations=sorted({r['operation'] for r in samples});assert operations==sorted(['stateHash','restore','restoreStepCheckpoint']+(['personalResumeStepSave'] if name=='personal-history' else []))
   for operation in operations:
    selected=[r for r in samples if r['operation']==operation];assert [r['round'] for r in selected]==list(range(5))
    for r in selected:
     assert r['warmup_iterations']>=300 and r['iterations']>=50 and r['elapsed_ns']>=1000000000 and r['allocated_bytes']>=0
     assert math.isclose(r['bytes_per_op'],r['allocated_bytes']/r['iterations']) and math.isclose(r['ns_per_op'],r['elapsed_ns']/r['iterations'])
    runs.append(dict(pair=pair,input=name,artifact=label,operation=operation,bytes_per_op=statistics.median(r['bytes_per_op'] for r in selected),ns_per_op=statistics.median(r['ns_per_op'] for r in selected)))
summary=read('measurement-summary.json');assert summary['runs']==runs and summary['fresh_jvms']==18 and len(summary['groups'])==10
assert all(a['finished_utc']<=b['started_utc'] for a,b in zip(timeline,timeline[1:]))
for g in summary['groups']:
 values={label:[r for r in runs if r['input']==g['input'] and r['operation']==g['operation'] and r['artifact']==label] for label in ['baseline','java21']}
 assert all(len(rows)==3 for rows in values.values())
 for metric in ['bytes_per_op','ns_per_op']:
  before=statistics.median(r[metric] for r in values['baseline']);after=statistics.median(r[metric] for r in values['java21']);assert g['baseline'][metric]==before and g['candidate'][metric]==after
  assert math.isclose(g['reductions_percent'][metric],100*(1-after/before),abs_tol=1e-10)
  for i in range(3):assert math.isclose(g['pairs'][i][metric+'_reduction_percent'],100*(1-values['java21'][i][metric]/values['baseline'][i][metric]),abs_tol=1e-10)
sys.path[:0]=[str(base),str(base/'load-scripts'),str(base/'reviewers')]
from review_first_candidate import audit as first_candidate
first_review=first_candidate(base)
assert first_review==read('first-candidate-review.json')
from review_outputs import audit as outputs
from audit_benchmark_evidence import audit as metrics
from audit_personal_records import audit as records
from audit_transition_fields import audit as fields
personal={};transactions={}
with tempfile.TemporaryDirectory(prefix='sg-ecology-digest-') as temporary:
 temp=Path(temporary)
 for name,inventory in [('compatibility.tar.gz','compatibility-files.json'),('runtime.tar.gz','runtime-files.json')]:
  payload=unpack(name);indexed=read(inventory);assert set(payload)==set(indexed)
  for name,raw in payload.items():
   assert indexed[name]==dict(bytes=len(raw),sha256=sha(raw));p=temp/name;p.parent.mkdir(parents=True,exist_ok=True);p.write_bytes(raw)
 output_review=outputs(temp)
 for name,digest in plan['input_hashes'].items():assert sha((temp/'inputs'/(name+'.checkpoint')).read_bytes())==digest
 for name,digest in plan['class_hashes'].items():assert sha((temp/'probe-classes'/name).read_bytes())==digest
 for name in ['boundary-22','boundary-23','boundary-24','max-network']:
  for suffix,folder,file in [('', 'inputs',name),('-next','baseline-results',name+'-step-1')]:assert new['stargenesis-sim/src/test/resources/ecology-hash/'+name+suffix+'.checkpoint']==(temp/folder/(file+'.checkpoint')).read_bytes()
 for label in ['paper-personal','folia-personal']:
  raw=read(label+'.json');directory=temp/label
  assert raw['lifecycle']=='completed' and not raw.get('error') and not raw.get('cleanup_errors')
  assert raw['server_exit']['code']==0 and raw['server_exit']['signal'] is None and raw['server_exit']['process_id']==raw['server_process']['pid']
  digest=artifacts['java21']['sha256'];assert raw['plugin_jar_sha256']==digest
  assert raw['benchmark_script_sha256']==sha((base/'load-scripts/server_benchmark.mjs').read_bytes()) and raw['personal_workload_script_sha256']==sha((base/'load-scripts/personal_storage_benchmark.mjs').read_bytes())
  assert raw['measured_duration_seconds']>=180 and raw['requested_duration_seconds']==180 and raw['g1_reserve_percent'] is None
  assert not any('G1ReservePercent' in x for x in raw['jvm_arguments']) and json.loads((directory/'ops.json').read_text())==[]
  log=(directory/'benchmark-server.log').read_text();assert 'StarGenesis stopped cleanly' in log and 'real-settlement=disabled' in log
  reviewed=metrics(raw,(directory/'benchmark-gc.log').read_text().splitlines(),digest);assert reviewed==read(label+'-metrics.json') and reviewed['evidence_consistent']
  persistent=records(directory,raw['workload']);persistent['document_transitions']=fields(directory);assert persistent==read(label+'-records.json')
  personal[label]=dict(seconds=raw['measured_duration_seconds'],transactions=persistent['transactions'],checkpoints=persistent['checkpoints'],periodic_gate=raw['performance_gate']['passed'],gc_gate=raw['gc_heap_gate']['passed'],heap_sample_max_mib=reviewed['statistics']['heap_used_mib']['max'],gc_max_mib=reviewed['gc']['maximum_before_mib_rounded'])
  rows=[json.loads(line) for line in (directory/'personal-transactions.jsonl').read_text().splitlines()];transactions[label]={(r['owner'],r['domain'],r['ordinal']):r['after']['sha256'] for r in rows if r['stage']=='transaction'}
 common=set(transactions['paper-personal'])&set(transactions['folia-personal']);assert common and all(transactions['paper-personal'][key]==transactions['folia-personal'][key] for key in common)
processes=read('processes.json');allowed={}
for label in ['paper-personal','folia-personal']:allowed[label+'-command.json']=0 if read(label+'.json')['passed'] else 1
assert all(r['exited'] and r['exit_code']==allowed.get(r['record'],0) for r in processes)
for a,b in [('build-sequence','validation'),('validation','measurement'),('measurement','runtime-sequence')]:assert read(a+'-command.json')['finished_utc']<=read(b+'-command.json')['started_utc']
print(json.dumps(dict(evidence_consistent=True,files=len(manifest),source_files=len(new),java_tests_per_jdk=1551,suites_per_jdk=148,compatibility=output_review,first_candidate=first_review,fresh_measurement_jvms=18,measurement_groups=10,personal=personal,common_personal_transactions_identical=len(common),recorded_processes_exited=len(processes),scope='Exact ecology checkpoints/hash/conservation and operation allocation counters; shared-host short runtime. Default heap observations preserved; not full-server speed, long-run/hardware/human/P9/release acceptance.'),indent=2))
