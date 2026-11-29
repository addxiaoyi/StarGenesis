import gzip,hashlib,json,sys,tarfile,tempfile
from pathlib import Path
sys.dont_write_bytecode=True
base=Path(sys.argv[1]).resolve();sha=lambda b:hashlib.sha256(b).hexdigest();read=lambda n:json.loads((base/n).read_text())
manifest=read('manifest.json');assert set(manifest)=={str(p.relative_to(base)) for p in base.rglob('*') if p.is_file()}-{'manifest.json'}
for name,digest in manifest.items():assert sha((base/name).read_bytes())==digest
sys.path[:0]=[str(base),str(base/'tools'),str(base/'reviewers')]
from summarize import allocation
from audit_benchmark_evidence import audit as metrics
from audit_personal_records import audit as records
from audit_transition_fields import audit as transitions
summary=read('summary.json')
for name,label in [('previous-allocation-projection.json.gz','previous'),('current-allocation-projection.json.gz','current')]:
 events=json.load(gzip.open(base/name,'rt'));actual=allocation(events)
 # JSON represents Counter.most_common pairs as arrays.
 assert json.loads(json.dumps(actual))==summary[label]
 if label=='current':assert not any(e['truncated'] for e in events)
rows=json.load(gzip.open(base/'live-classes.json.gz','rt'));expected=summary['live_histogram']
assert len(rows)==expected['class_rows'] and rows[:15]==expected['top_classes']
assert sum(r['instances'] for r in rows)==expected['instances']
assert sum(r['bytes'] for r in rows)==expected['shallow_bytes']
assert sum(r['bytes'] for r in rows if 'stargenesis' in r['class_name'])==expected['plugin_named_class_shallow_bytes']
assert len(summary['limitations'])==5
raw=read('current-profile.json');assert raw['lifecycle']=='completed' and not raw.get('error') and not raw.get('cleanup_errors')
assert raw['server_exit']['code']==0 and raw['g1_reserve_percent'] is None and '-Xmx512M' in raw['jvm_arguments']
assert raw['plugin_jar_sha256']==read('plan.json')['current_plugin_sha256']
with tempfile.TemporaryDirectory(prefix='sg-heap-audit-') as folder:
 root=Path(folder);inventory=read('runtime-files.json')
 with tarfile.open(base/'runtime.tar.gz') as tar:
  members=tar.getmembers();assert len(members)==len(inventory)
  for member in members:
   assert member.isfile() and not member.name.startswith('/') and '..' not in Path(member.name).parts
   data=tar.extractfile(member).read();assert inventory[member.name]==dict(bytes=len(data),sha256=sha(data))
   p=root/member.name;p.parent.mkdir(parents=True,exist_ok=True);p.write_bytes(data)
 directory=root/'current-profile';assert json.loads((directory/'ops.json').read_text())==[]
 log=(directory/'benchmark-gc.log').read_text().splitlines();metric=metrics(raw,log,raw['plugin_jar_sha256']);assert metric==read('metric-review.json') and metric['evidence_consistent']
 persisted=records(directory,raw['workload']);persisted.pop('latency_ms');persisted['document_transitions']=transitions(directory);assert persisted==read('record-review.json')
 assert any('Pause Full (Heap Inspection Initiated GC)' in line for line in log)
 assert 'StarGenesis stopped cleanly' in (directory/'benchmark-server.log').read_text()
for row in read('processes.json'):assert row['exited'] and row['exit_code']==(1 if row['record']=='current-profile-command.json' else 0)
print(json.dumps(dict(evidence_consistent=True,files=len(manifest),runtime=summary['runtime'],allocation_events=summary['current']['events'],live_shallow_bytes=expected['shallow_bytes'],scope='Sampled allocation and one GC-perturbed live histogram; no retained ownership, no leak exclusion, no natural-heap performance pass.'),indent=2))
