"""Portable review of precise benchmark endpoints and unchanged historical outcomes."""
import hashlib,importlib.util,json,re,sys,tarfile,tempfile
from datetime import datetime,timedelta
from pathlib import Path

sys.dont_write_bytecode=True
base=Path(sys.argv[1]).resolve();sha=lambda data:hashlib.sha256(data).hexdigest()
read=lambda name:json.loads((base/name).read_text())
manifest=read('manifest.json')
assert set(manifest)=={str(p.relative_to(base)) for p in base.rglob('*') if p.is_file()}-{'manifest.json'}
for name,digest in manifest.items():
 p=base/name;assert not p.is_symlink() and p.resolve().is_relative_to(base) and sha(p.read_bytes())==digest,name

def load(name,path):
 spec=importlib.util.spec_from_file_location(name,path);module=importlib.util.module_from_spec(spec);spec.loader.exec_module(module);return module

old=load('historical_auditor',base/'baseline-tools/audit_benchmark_evidence.py')
new=load('current_auditor',base/'tools/audit_benchmark_evidence.py')
for item in read('historical-review.json'):
 label=item['label'];data=(base/'history'/(label+'.json')).read_bytes();log=(base/'history'/(label+'-gc.log')).read_bytes()
 assert sha(data)==item['result_sha256'] and sha(log)==item['gc_sha256']
 raw=json.loads(data);before=old.audit(raw,log.decode().splitlines(),raw['plugin_jar_sha256']);after=new.audit(raw,log.decode().splitlines(),raw['plugin_jar_sha256'])
 assert before==after and after['evidence_consistent']
 assert sha(json.dumps(after,sort_keys=True).encode())==item['reports_sha256']

baseline=[json.loads(line) for line in (base/'baseline-reproduction-02.jsonl').read_text().splitlines()]
assert len(baseline)==2 and all(row['rounded_gate']['passed']!=row['expected']==row['exact_gate']['passed'] for row in baseline)
cases=[json.loads(line) for line in (base/'window-cases.log').read_text().splitlines()]
assert len(cases)==35
old_mismatches=0
for row in cases:
 window=row['window'];duration=window['measured_duration_milliseconds']
 start=datetime.fromisoformat(window['benchmark_started_at']);end=datetime.fromisoformat(window['benchmark_finished_at'])
 assert end-start==timedelta(milliseconds=duration) and window['measured_duration_seconds']==duration/1000
 observations=new.gc_observations(row['log'].splitlines(),window['benchmark_started_at'],duration/1000)
 expected=row['offset']>0
 assert row['expected_passed']==row['current']['passed']==expected
 assert observations['collection_summaries']==row['current']['collection_summaries']==(1 if expected else 2)
 assert observations['maximum_before_mib_rounded']==row['current']['maximum_before_mib_rounded']==(434 if expected else 490)
 old_mismatches+=row['baseline']['passed']!=expected
assert old_mismatches>0
assert '# tests 34' in (base/'node-tests.log').read_text() and '# fail 0' in (base/'node-tests.log').read_text()
assert 'Ran 17 tests' in (base/'python-tests.log').read_text() and (base/'python-tests.log').read_text().strip().endswith('OK')
assert all(read(name+'-command.json')['exit_code']==0 for name in ['node-tests','python-tests','historical-review','window-cases','runtime-sequence'])
for name,digest in read('script-hashes.json').items():assert sha((base/'tools'/name).read_bytes())==digest
assert read('source-binding.json')['java_source_unchanged'] and read('source-binding.json')['plugin_unchanged']
sys.path[:0]=[str(base/'reviewers')]
from audit_personal_records import audit as records
from audit_transition_fields import audit as fields
runtime={};transactions={}
with tempfile.TemporaryDirectory(prefix='sg-window-audit-') as temporary:
 root=Path(temporary);inventory=read('runtime-files.json')
 with tarfile.open(base/'runtime.tar.gz') as tar:
  members=tar.getmembers();assert all(m.isfile() and not m.name.startswith('/') and '..' not in Path(m.name).parts for m in members)
  assert len(members)==len(inventory) and {m.name for m in members}==set(inventory)
  for member in members:
   data=tar.extractfile(member).read();assert inventory[member.name]==dict(bytes=len(data),sha256=sha(data))
   p=root/member.name;p.parent.mkdir(parents=True,exist_ok=True);p.write_bytes(data)
 for label in ['paper-personal','folia-personal']:
  raw=read(label+'.json');directory=root/label
  assert raw['benchmark_format_version']==3 and raw['lifecycle']=='completed'
  assert not raw.get('error') and not raw.get('cleanup_errors')
  assert raw['plugin_jar_sha256']==read('plan.json')['plugin_sha256']
  assert raw['benchmark_script_sha256']==read('script-hashes.json')['server_benchmark.mjs']
  assert raw['requested_duration_seconds']==120 and raw['measured_duration_seconds']>=120
  assert raw['g1_reserve_percent'] is None and not any('G1ReservePercent' in arg for arg in raw['jvm_arguments'])
  assert json.loads((directory/'ops.json').read_text())==[]
  assert raw['server_exit']['code']==0 and raw['server_exit']['signal'] is None and raw['server_exit']['process_id']==raw['server_process']['pid']
  assert datetime.fromisoformat(raw['cleanup_started_at'])<=datetime.fromisoformat(raw['server_exit']['observed_at'])
  log=(directory/'benchmark-gc.log').read_text().splitlines()
  review=new.audit(raw,log,raw['plugin_jar_sha256']);assert review['evidence_consistent'] and review==read(label+'-metrics.json')
  persisted=records(directory,raw['workload']);persisted['document_transitions']=fields(directory)
  assert persisted==read(label+'-records.json')
  server_log=(directory/'benchmark-server.log').read_text();assert 'StarGenesis stopped cleanly' in server_log and 'real-settlement=disabled' in server_log
  # Check the archived log against explicit endpoints without duration rounding or the auditor's filter.
  start=datetime.fromisoformat(raw['benchmark_started_at']);end=datetime.fromisoformat(raw['benchmark_finished_at'])
  selected=[];after=[]
  for line in log:
   m=re.match(r'^\[([^]]+)\].*\[gc\s*\]\s+GC\((\d+)\) Pause .* (\d+)M->\d+M\(\d+M\)',line)
   if m:
    at=datetime.fromisoformat(m[1])
    if start<=at<=end:selected.append(int(m[3]))
    if at>end:after.append(int(m[3]))
  assert len(selected)==raw['gc_heap_gate']['collection_summaries'] and max(selected)==raw['gc_heap_gate']['maximum_before_mib_rounded']
  runtime[label]=dict(duration_milliseconds=raw['measured_duration_milliseconds'],transactions=persisted['transactions'],checkpoints=persisted['checkpoints'],
   measured_gc_summaries=len(selected),post_window_gc_summaries=len(after),gc_peak_mib=max(selected),
   periodic_heap_peak_mib=review['statistics']['heap_used_mib']['max'],periodic_gate=raw['performance_gate']['passed'],gc_gate=raw['gc_heap_gate']['passed'])
  rows=[json.loads(line) for line in (directory/'personal-transactions.jsonl').read_text().splitlines()]
  transactions[label]={(r['owner'],r['domain'],r['ordinal']):r['after']['sha256'] for r in rows if r['stage']=='transaction'}
common=set(transactions['paper-personal'])&set(transactions['folia-personal'])
assert common and all(transactions['paper-personal'][key]==transactions['folia-personal'][key] for key in common)
processes=read('processes.json')
for row in processes:
 expected=(0 if read(row['record'].replace('-command.json','.json'))['passed'] else 1) if row['record'] in ['paper-personal-command.json','folia-personal-command.json'] else 0
 assert row['exited'] and row['exit_code']==expected
print(json.dumps(dict(evidence_consistent=True,files=len(manifest),node_tests=34,python_tests=17,window_cases=35,old_window_misclassifications=old_mismatches,
 historical_reports_unchanged=4,runtime=runtime,common_transactions_identical=len(common),recorded_processes_exited=len(processes),
 scope='Millisecond benchmark endpoint and audit correctness. No Java plugin change, new long-run/default heap pass, external acceptance or release.'),indent=2))
