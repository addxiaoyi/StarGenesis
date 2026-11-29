"""Portable checks of identifier compatibility, allocation samples and persisted live workflows."""
import hashlib,json,re,sys,tarfile,tempfile,xml.etree.ElementTree as ET
from pathlib import Path
sys.dont_write_bytecode=True
base=Path(sys.argv[1]).resolve();sha=lambda b:hashlib.sha256(b).hexdigest();read=lambda n:json.loads((base/n).read_text())
manifest=read('manifest.json');assert set(manifest)=={str(p.relative_to(base)) for p in base.rglob('*') if p.is_file()}-{'manifest.json'}
for name,digest in manifest.items():
 path=base/name;assert path.resolve().is_relative_to(base) and not path.is_symlink() and sha(path.read_bytes())==digest,name

def extract(archive,destination,expected=None):
 with tarfile.open(archive) as tar:
  members=tar.getmembers();files=[m for m in members if m.isfile()]
  assert len({m.name for m in files})==len(files)
  if expected is not None:assert {m.name for m in files}==set(expected)
  for member in members:
   assert not member.name.startswith('/') and '..' not in Path(member.name).parts
   assert member.isdir() or member.isfile()
   if member.isdir():continue
   data=tar.extractfile(member).read()
   if expected is not None:assert expected[member.name]==dict(bytes=len(data),sha256=sha(data))
   path=destination/member.name;path.parent.mkdir(parents=True,exist_ok=True);path.write_bytes(data)

sys.path[:0]=[str(base),str(base/'tools'),str(base/'reviewers')]
from review_codec import audit as codec
from summarize_results import measurement_summary,runtime_summary
from audit_benchmark_evidence import audit as metrics
from audit_personal_records import audit as records
from audit_transition_fields import audit as fields
assert read('build-sequence-command.json')['exit_code']==0 and read('validation-sequence-command.json')['exit_code']==0
for label in ['java21','java25']:
 with tarfile.open(base/label/'reports.tar.gz') as tar:
  roots=[ET.fromstring(tar.extractfile(m).read()) for m in tar.getmembers() if m.isfile() and Path(m.name).name.startswith('TEST-') and m.name.endswith('.xml')]
 counts={key:sum(int(r.get(key,0)) for r in roots) for key in ['tests','failures','errors','skipped']};counts['suites']=len(roots)
 assert counts==read(label+'/build.json')['junit']==dict(tests=1556,failures=0,errors=0,skipped=0,suites=150)
 assert '# tests 10' in (base/(label+'-interop.log')).read_text() and '# fail 0' in (base/(label+'-interop.log')).read_text()
assert '# tests 75' in (base/'organization-signing.log').read_text() and '# fail 0' in (base/'organization-signing.log').read_text()
assert (base/'baseline-public-api.txt').read_bytes()==(base/'java21-public-api.txt').read_bytes()
artifacts=read('artifacts.json');old,new=artifacts['baseline']['entries'],artifacts['java21']['entries']
assert old.keys()==new.keys()
assert sorted(k for k in old if old[k]!=new[k])==read('validation.json')['changed_java21_entries']==['dev/stargenesis/api/design/DesignId.class','dev/stargenesis/design/Checks.class']
models=read('baseline-model.json');assert models==read('java21-model.json')==read('java25-model.json')
cases=read('model-cases.json');assert len(cases)==len(models)==2383
for case in cases:
 value=case['value'];valid=False
 if value is not None:
  if case['validator']=='id':valid=bool(re.fullmatch(r'[a-z][a-z0-9_-]{0,31}:[a-z0-9][a-z0-9_./-]{0,94}',value)) and len(value)<=128 and '..' not in value and not value.endswith('/')
  else:valid=bool(re.fullmatch(r'[a-z][a-z0-9_:-]{0,63}',value))
 assert models[case['name']]['accepted']==case['accepted']==valid
 if not valid:
  null_id=value is None and case['validator']=='id'
  assert models[case['name']]['exception']==('java.lang.NullPointerException' if null_id else 'java.lang.IllegalArgumentException')
  assert models[case['name']]['message']==('value' if null_id else 'Invalid design ID' if case['validator']=='id' else 'Invalid bounded token')
measurements=measurement_summary(base);assert measurements==read('measurements-summary.json')
for name,digest in read('probe-hashes.json').items():assert sha((base/name).read_bytes())==digest
for name,digest in read('script-hashes.json').items():assert sha((base/name).read_bytes())==digest
with tempfile.TemporaryDirectory(prefix='sg-identifier-audit-') as folder:
 root=Path(folder);extract(base/'source.tar.gz',root/'source')
 source=read('source-hashes.json')
 assert {str(p.relative_to(root/'source')) for p in (root/'source').rglob('*') if p.is_file()}==set(source)
 for name,digest in source.items():assert sha((root/'source'/name).read_bytes())==digest
 extract(base/'compatibility.tar.gz',root)
 for name,digest in read('input-hashes.json').items():assert sha((root/'inputs'/name).read_bytes())==digest
 codec_review=codec(root);assert codec_review==json.loads((base/'codec-review.log').read_text())
 extract(base/'runtime.tar.gz',root,read('runtime-files.json'))
 for label in ['paper-personal','folia-personal']:
  raw=read(label+'.json');directory=root/label
  assert raw['lifecycle']=='completed' and not raw.get('error') and not raw.get('cleanup_errors')
  assert raw['plugin_jar_sha256']==artifacts['java21']['sha256']
  assert raw['benchmark_script_sha256']==read('script-hashes.json')['tools/server_benchmark.mjs']
  assert raw['requested_duration_seconds']==120 and raw['measured_duration_seconds']>=120
  assert raw['g1_reserve_percent'] is None and '-Xmx512M' in raw['jvm_arguments']
  assert json.loads((directory/'ops.json').read_text())==[] and raw['server_exit']['code']==0
  metric=metrics(raw,(directory/'benchmark-gc.log').read_text().splitlines(),raw['plugin_jar_sha256'])
  assert metric==read(label+'-metrics.json') and metric['evidence_consistent']
  persisted=records(directory,raw['workload']);persisted['document_transitions']=fields(directory);assert persisted==read(label+'-records.json')
  assert 'StarGenesis stopped cleanly' in (directory/'benchmark-server.log').read_text()
  assert 'real-settlement=disabled' in (directory/'benchmark-server.log').read_text()
  for suffix in ['', '-records', '-metrics']:(root/(label+suffix+'.json')).write_bytes((base/(label+suffix+'.json')).read_bytes())
 runtime=runtime_summary(root);assert runtime==read('runtime-summary.json')
for row in read('processes.json'):
 expected=(0 if read(row['record'].replace('-command.json','.json'))['passed'] else 1) if row['record'] in ['paper-personal-command.json','folia-personal-command.json'] else 0
 assert row['exited'] and row['exit_code']==expected
print(json.dumps(dict(evidence_consistent=True,files=len(manifest),tests_per_jdk=1556,model_cases=2383,codec=codec_review,measurement_jvms=measurements['jvms'],measurement_samples=measurements['samples'],runtime=runtime,scope='Exact identifier/token grammar and wire compatibility, operation allocation reduction, short live workflow regression. No new default full-heap, 30-minute, human, organization or target-hardware acceptance.'),indent=2))
