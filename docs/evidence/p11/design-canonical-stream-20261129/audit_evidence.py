"""Portable read-only review of canonical wire compatibility, allocation and runtime records."""
import collections,hashlib,json,math,statistics,sys,tarfile,tempfile,xml.etree.ElementTree as ET
from pathlib import Path
sys.dont_write_bytecode=True
base=Path(sys.argv[1]).resolve();sha=lambda raw:hashlib.sha256(raw).hexdigest()
read=lambda name:json.loads((base/name).read_text())
manifest=read('manifest.json')
assert set(manifest)=={str(p.relative_to(base)) for p in base.rglob('*') if p.is_file()}-{'manifest.json'}
for name,digest in manifest.items():
 p=base/name;assert not p.is_symlink() and p.resolve().is_relative_to(base) and sha(p.read_bytes())==digest,name
assert not (base/'baseline.jfr').exists() and not (base/'allocation-export.log').exists()
def unpack(name):
 with tarfile.open(base/name) as tar:
  members=[m for m in tar.getmembers() if not m.isdir()]
  assert all(m.isfile() and not m.name.startswith('/') and '..' not in Path(m.name).parts for m in members)
  assert len({m.name for m in members})==len(members)
  return {m.name:tar.extractfile(m).read() for m in members}
old,new=unpack('baseline-source.tar.gz'),unpack('source.tar.gz')
assert {n:sha(v) for n,v in old.items()}==read('baseline-source-hashes.json')
assert {n:sha(v) for n,v in new.items()}==read('source-hashes.json')
assert len(old)==410 and len(new)==412
assert set(new)-set(old)=={'stargenesis-design/src/test/resources/canonical-blueprint.json','stargenesis-design/src/test/resources/canonical-blueprint-unicode.json'}
assert not set(old)-set(new)
assert {n for n in old if old[n]!=new[n]}=={'stargenesis-design/src/main/java/dev/stargenesis/design/DesignCodec.java','stargenesis-design/src/test/java/dev/stargenesis/design/DesignCodecTest.java'}
assert old['stargenesis-design/src/main/java/dev/stargenesis/design/DesignCodec.java']==(base/'baseline-codec.java').read_bytes()
artifacts=read('artifacts.json')
for label in ['java21','java25']:
 suites=[ET.fromstring(raw) for name,raw in unpack(label+'-reports.tar.gz').items() if Path(name).name.startswith('TEST-') and name.endswith('.xml')]
 counts={k:sum(int(s.get(k,0)) for s in suites) for k in ['tests','failures','errors','skipped']};counts['suites']=len(suites)
 assert counts==read(label+'-build.json')['junit']==dict(tests=1547,failures=0,errors=0,skipped=0,suites=147)
 assert read(label+'-build.json')['plugin_sha256']==artifacts[label]['sha256']
 assert read(label+'-verify-command.json')['exit_code']==0 and read(label+'-interop-command.json')['exit_code']==0
 prior,current=artifacts['baseline']['entries'],artifacts[label]['entries']
 comparison=dict(added=sorted(current.keys()-prior.keys()),removed=sorted(prior.keys()-current.keys()),changed=sorted(n for n in prior.keys()&current.keys() if prior[n]!=current[n]))
 assert comparison==read('artifact-comparison.json')[label]
 if label=='java21':
  assert not comparison['added'] and not comparison['removed']
  assert all(n.startswith('dev/stargenesis/design/DesignCodec') for n in comparison['changed'])
for suffix,values in read('codec-signatures.json').items():
 assert values['baseline']==values['java21']
 for label in ['baseline','java21']:
  name=label+'-codec-'+suffix.lstrip('$')+'.log'
  assert sha((base/name).read_bytes())==values[label]
assert read('target-artifact.json')['sha256']==artifacts['java21']['sha256']
projection=read('baseline-allocation-projection.json');totals=collections.Counter();callers=collections.Counter()
for event in projection:
 stack=event['stack'];weight=event['weight'];assert weight>=0
 totals['all']+=weight
 own=[n for n in stack if n.startswith('dev/stargenesis/') and '/internal/' not in n]
 if own:totals['plugin_stack']+=weight;callers[own[0]]+=weight
 if any(n.startswith('dev/stargenesis/design/DesignCodec.') for n in stack):
  totals['codec_stack']+=weight
  if any('/SerializerProvider._create' in n or '/DeserializerCache._create' in n or '/POJOPropertiesCollector.collectAll' in n for n in stack):totals['codec_binding_cache_construction']+=weight
 if 'dev/stargenesis/design/DesignCodec.<init>' in stack:totals['codec_constructor']+=weight
profile=read('baseline-profile-analysis.json');assert profile['events']==len(projection)
assert dict(totals)==profile['estimated_weight_bytes'] and [list(x) for x in callers.most_common(20)]==profile['top_plugin_callers']
assert 'DesignCodec.canonical' in profile['top_plugin_callers'][0][0]
plan=read('measurement-plan.json');assert plan['order']==[['baseline','java21'],['java21','baseline'],['baseline','java21']]
assert plan['warmup_ms']==4000 and plan['sample_ms']==1000 and plan['rounds']==5
assert plan['artifacts']=={k:artifacts[k]['sha256'] for k in ['baseline','java21']}
assert plan['probe_sha256']==sha((base/'DesignCodecAllocationProbe.java').read_bytes())
assert read('measurement-state.json')['lifecycle']=='completed'
assert len(read('measurement-state.json')['completed'])==18
runs=[];timeline=[]
for pair,labels in enumerate(plan['order']):
 for name in plan['inputs']:
  for label in labels:
   key=f'pair-{pair}-{name}-{label}';command=read(key+'-command.json');assert command['exit_code']==0;timeline.append(command)
   rows=[json.loads(line) for line in (base/(key+'.log')).read_text().splitlines()];header,samples=rows[0],rows[1:]
   assert header['input_sha256']==plan['input_hashes'][name] and header['lifecycle']
   assert header['warmup_ms']==4000 and header['sample_ms']==1000 and header['rounds']==5
   operations=sorted({r['operation'] for r in samples})
   assert operations==sorted(['freshLoad','freshWriteEdited','reusedWriteEdited']+(['editorResumeChangePreviewCheckpoint'] if name=='program-64' else []))
   for operation in operations:
    selected=[r for r in samples if r['operation']==operation]
    assert [r['round'] for r in selected]==list(range(5))
    for r in selected:
     assert r['warmup_iterations']>=500 and r['iterations']>=100 and r['elapsed_ns']>=1000000000
     assert r['allocated_bytes']>=0 and math.isclose(r['bytes_per_op'],r['allocated_bytes']/r['iterations']) and math.isclose(r['ns_per_op'],r['elapsed_ns']/r['iterations'])
    runs.append(dict(pair=pair,input=name,artifact=label,operation=operation,bytes_per_op=statistics.median(r['bytes_per_op'] for r in selected),ns_per_op=statistics.median(r['ns_per_op'] for r in selected)))
summary=read('measurement-summary.json');assert runs==summary['runs'] and summary['fresh_jvms']==18
assert all(a['finished_utc']<=b['started_utc'] for a,b in zip(timeline,timeline[1:]))
for group in summary['groups']:
 values={label:[r for r in runs if r['input']==group['input'] and r['operation']==group['operation'] and r['artifact']==label] for label in ['baseline','java21']}
 assert all(len(v)==3 for v in values.values())
 for metric in ['bytes_per_op','ns_per_op']:
  before=statistics.median(r[metric] for r in values['baseline']);after=statistics.median(r[metric] for r in values['java21'])
  assert group['baseline'][metric]==before and group['candidate'][metric]==after
  assert math.isclose(group['reductions_percent'][metric],100*(1-after/before),abs_tol=1e-10)
  for i in range(3):assert math.isclose(group['pairs'][i][metric+'_reduction_percent'],100*(1-values['java21'][i][metric]/values['baseline'][i][metric]),abs_tol=1e-10)
assert len(summary['groups'])==10
for label in ['java21-interop','java25-interop','organization-signing']:
 lines=(base/(label+'.log')).read_text().splitlines();total=75 if label=='organization-signing' else 10
 assert f'# tests {total}' in lines and f'# pass {total}' in lines and '# fail 0' in lines and '# skipped 0' in lines
sys.path[:0]=[str(base),str(base/'load-scripts'),str(base/'reviewers')]
from review_codec import audit as codec
from audit_benchmark_evidence import audit as metrics
from audit_personal_records import audit as records
from audit_transition_fields import audit as fields
personal={};transactions={}
with tempfile.TemporaryDirectory(prefix='sg-canonical-audit-') as temporary:
 temp=Path(temporary)
 for archive,inventory in [('compatibility.tar.gz','compatibility-files.json'),('runtime.tar.gz','runtime-files.json')]:
  payload=unpack(archive);indexed=read(inventory);assert set(payload)==set(indexed)
  for name,raw in payload.items():
   assert indexed[name]==dict(bytes=len(raw),sha256=sha(raw));p=temp/name;p.parent.mkdir(parents=True,exist_ok=True);p.write_bytes(raw)
 codec_review=codec(temp)
 for source,result in [('canonical-blueprint.json','canonical-blueprint-0-load.json'),('canonical-blueprint-unicode.json','canonical-blueprint-1-load.json')]:
  assert new['stargenesis-design/src/test/resources/'+source]==(temp/'baseline-results'/result).read_bytes()
 for name,digest in plan['input_hashes'].items():assert sha((temp/'inputs'/(name+'.json')).read_bytes())==digest
 for name,digest in plan['class_hashes'].items():assert sha((temp/'probe-classes'/name).read_bytes())==digest
 for label in ['baseline-profile','paper-personal','folia-personal']:
  raw=read(label+'.json');directory=temp/label
  assert raw['lifecycle']=='completed' and not raw.get('error') and not raw.get('cleanup_errors')
  assert raw['server_exit']['code']==0 and raw['server_exit']['signal'] is None and raw['server_exit']['process_id']==raw['server_process']['pid']
  digest=artifacts['baseline' if label=='baseline-profile' else 'java21']['sha256'];assert raw['plugin_jar_sha256']==digest
  assert raw['benchmark_script_sha256']==sha((base/'load-scripts/server_benchmark.mjs').read_bytes())
  assert raw['personal_workload_script_sha256']==sha((base/'load-scripts/personal_storage_benchmark.mjs').read_bytes())
  assert raw['measured_duration_seconds']>=180 and raw['requested_duration_seconds']==180 and raw['g1_reserve_percent'] is None
  assert not any('G1ReservePercent' in x for x in raw['jvm_arguments'])
  assert json.loads((directory/'ops.json').read_text())==[]
  log=(directory/'benchmark-server.log').read_text();assert 'StarGenesis stopped cleanly' in log and 'real-settlement=disabled' in log
  reviewed=metrics(raw,(directory/'benchmark-gc.log').read_text().splitlines(),digest)
  assert reviewed==read(label+'-metrics.json') and reviewed['evidence_consistent']
  persistent=records(directory,raw['workload']);persistent['document_transitions']=fields(directory);assert persistent==read(label+'-records.json')
  personal[label]=dict(seconds=raw['measured_duration_seconds'],transactions=persistent['transactions'],checkpoints=persistent['checkpoints'],periodic_gate=raw['performance_gate']['passed'],gc_gate=raw['gc_heap_gate']['passed'],heap_sample_max_mib=reviewed['statistics']['heap_used_mib']['max'],gc_max_mib=reviewed['gc']['maximum_before_mib_rounded'])
  rows=[json.loads(line) for line in (directory/'personal-transactions.jsonl').read_text().splitlines()]
  transactions[label]={(r['owner'],r['domain'],r['ordinal']):r['after']['sha256'] for r in rows if r['stage']=='transaction'}
 common=set.intersection(*(set(rows) for rows in transactions.values()));assert common
 assert all(len({rows[key] for rows in transactions.values()})==1 for key in common)
processes=read('processes.json');allowed={'preparation-command.json':1,'preparation-v2-command.json':1,'baseline-compatibility-command.json':1,'baseline-compatibility-v2-command.json':1}
for label in ['baseline-profile','paper-personal','folia-personal']:allowed[label+'-command.json']=0 if read(label+'.json')['passed'] else 1
allowed['baseline-profile-runner.json']=allowed['baseline-profile-command.json']
assert all(r['exited'] and r['exit_code']==allowed.get(r['record'],0) for r in processes)
assert read('build-sequence-command.json')['finished_utc']<=read('validation-command.json')['started_utc']
assert read('validation-command.json')['finished_utc']<=read('measurement-command.json')['started_utc']
assert read('measurement-command.json')['finished_utc']<=read('runtime-sequence-command.json')['started_utc']
print(json.dumps(dict(evidence_consistent=True,files=len(manifest),source_files=len(new),java_tests_per_jdk=1547,suites_per_jdk=147,codec=codec_review,profile_events=len(projection),fresh_measurement_jvms=18,measurement_groups=len(summary['groups']),personal=personal,common_personal_transactions_identical=len(common),recorded_processes_exited=len(processes),scope='Sampled allocation diagnosis, exact codec/editor operation allocation counters and canonical/functional compatibility. Shared host; default heap failures retained; not full-server speed, long-run/human/hardware/P9/release acceptance.'),indent=2))
