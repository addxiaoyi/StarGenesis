"""Portable review of async command boundaries, both builds, synthetic runtime recovery and prior-candidate latency."""
import hashlib,json,re,sys
from pathlib import Path
import xml.etree.ElementTree as ET
sys.dont_write_bytecode=True

def audit(manifest):
 assert __debug__
 manifest=Path(manifest).resolve();record=json.loads(manifest.read_text());root=manifest.parent/record['archive_directory']
 assert root.is_dir() and root.resolve().is_relative_to(manifest.parent)
 assert record['source_commit'].startswith('41534b0') and record['tool_commit'].startswith('5adde94')
 files={str(p.relative_to(root)) for p in root.rglob('*') if p.is_file()}
 assert files==set(record['files']) and len(files)==record['file_count']
 for name,digest in record['files'].items():
  path=root/name;assert not path.is_symlink() and path.resolve().is_relative_to(root)
  assert hashlib.sha256(path.read_bytes()).hexdigest()==digest,name
 inputs=json.loads((root/'inputs.json').read_text());plan=json.loads((root/'plan.json').read_text())
 assert inputs['source_commit']==plan['source_commit']==record['source_commit']
 assert plan['tool_commit']==record['tool_commit']
 for name,digest in inputs['sources'].items():
  if name=='scripts/settlement_recovery_smoke.mjs':digest=plan['script_sha256']
  assert record['files']['source/'+name]==digest
 sys.path.insert(0,str(root));import review_runtime,latency_review
 for version in ['21','25']:
  base=root/('java'+version);build=json.loads((base/'build.json').read_text())
  totals=dict(tests=0,errors=0,failures=0,skipped=0);async_cases=set()
  for path in (base/'reports').rglob('TEST-*.xml'):
   suite=ET.parse(path).getroot()
   for key in totals:totals[key]+=int(suite.attrib[key])
   assert all(not case.findall('failure') and not case.findall('error') for case in suite.findall('testcase'))
   if suite.attrib['name']=='dev.stargenesis.paper.SettlementCommandExecutorTest':
    async_cases={case.attrib['name'] for case in suite.findall('testcase')};assert len(async_cases)==21
  assert len(async_cases)==21
  for prefix in ['permissionRevokedAtCommitAdmission','shutdownLetsAdmittedDecisionAndCursorFinish',
   'shutdownBeforeCommitAdmission','timedOutRunningProviderCannotCommit','shutdownReportsAlreadyRunningProvider',
   'uninterruptibleStorageShutdownReportsTimeout','providerIdentityChangedAtCommitAdmission']:
   assert any(name.startswith(prefix) for name in async_cases),prefix
  assert totals==build['tests']==dict(tests=1153,errors=0,failures=0,skipped=0)
  assert build['plugin_sha256']==record['plugins'][version]
  assert '[INFO] BUILD SUCCESS' in (root/('verify-java'+version+'.log')).read_text()
  node=(root/('node-java'+version+'.log')).read_text()
  for field,value in [('tests',135),('pass',135),('fail',0),('cancelled',0),('skipped',0)]:
   assert re.findall(r'^# '+field+r' (\d+)$',node,re.M)==[str(value)]
  index=json.loads((base/'artifact-index.json').read_text())
  assert len(index['sdk_classes'])==29
  assert all(index['plugin_classes'][n]==d for n,d in index['sdk_classes'].items())
  assert len(index['changed_since_storage_candidate'])==13
  assert all(n.startswith(tuple('dev/stargenesis/paper/'+c for c in ['SettlementCommandExecutor',
   'SettlementJournalCommands','SettlementRecoveryCommands','StarGenesisPlugin'])) for n in index['changed_since_storage_candidate'])
 assert re.search(r'Ran 32 tests in [\d.]+s\s+OK\s*$',(root/'python-tests.log').read_text())
 assert 'PASS:' in (root/'boundaries.log').read_text()
 assert 'Tests run: 68, Failures: 0, Errors: 0, Skipped: 0' in (root/'async-targeted-02.log').read_text()
 reports=[]
 for kind in ['paper','folia']:
  name='settlement-'+kind+'-01';worker=json.loads((root/(name+'-worker.json')).read_text())
  assert worker['exit_code']==0 and worker['finished_at'] and worker['command']==plan['tasks'][name]
  raw=json.loads((root/'review'/name/'result.json').read_text())
  assert raw['kind']==kind and raw['plugin_sha256']==record['plugins']['21']==plan['plugin_sha256']
  assert raw['sdk_sha256']==json.loads((root/'java21/build.json').read_text())['sdk_sha256']
  assert raw['script_sha256']==worker['script_sha256']==plan['script_sha256']
  for source,digest in raw['fixture_sources'].items():
   assert record['files']['source/scripts/fixtures/settlement-observer/'+source]==digest
  report=json.loads(json.dumps(review_runtime.review(root/'review'/name)))
  assert report==json.loads((root/(kind+'-audit.json')).read_text());reports.append(report)
 assert reports[0]['decoded']['final_sagas']==reports[1]['decoded']['final_sagas']
 latency=latency_review.review(root/'latency');assert latency==json.loads((root/'latency-audit.json').read_text())
 observed=json.loads((root/'owned-processes.json').read_text())
 assert observed['processes'] and all(not p['present_at_observation'] for p in observed['processes'])
 return dict(passed=True,files=len(files),java_tests_each=1153,async_boundary_tests=21,targeted_tests=68,
  node_tests_each=135,python_tests=32,runtime_checks=sum(r['checks'] for r in reports),runtime_lifecycles=8,
  runtime_sagas=16,runtime_decisions=18,callback_counts={kind:r['callback_counts'] for kind,r in zip(['paper','folia'],reports)},
  latency_measured_samples=latency['measured_samples'],latency_warmups=latency['warmup_samples'],
  latency_decisions=sum(v for k,v in latency['decoded'].items() if k!='final-sagas'),
  observed_exited_pids=len(observed['processes']))
if __name__=='__main__':print(json.dumps(audit(sys.argv[1]),ensure_ascii=False,indent=2))
