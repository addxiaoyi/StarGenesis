"""Portable evidence audit; reruns only the independent byte readers, not servers/builds."""
from pathlib import Path
import hashlib,json,statistics,subprocess,sys,tarfile,xml.etree.ElementTree as ET
base=Path(sys.argv[1]).resolve()
summary=json.loads(base.with_suffix('.json').read_text())
def sha(path):return hashlib.sha256(path.read_bytes()).hexdigest()
prefix='docs/evidence/p4/'+base.name+'/'
assert len(summary['files'])==len({row['path'] for row in summary['files']})
for row in summary['files']:
 assert row['path'].startswith(prefix)
 path=base/row['path'][len(prefix):]
 assert path.resolve().is_relative_to(base) and path.is_file() and not path.is_symlink()
 assert path.stat().st_size==row['bytes'] and sha(path)==row['sha256'],row['path']
assert {str(p.relative_to(base)) for p in base.rglob('*') if p.is_file()}=={row['path'][len(prefix):] for row in summary['files']}
for java in ['java21','java25']:
 with tarfile.open(base/java/'reports.tar.gz') as archive:
  reports=[ET.fromstring(archive.extractfile(member).read()) for member in archive.getmembers() if member.isfile() and Path(member.name).name.startswith('TEST-') and member.name.endswith('.xml')]
 counts={key:sum(int(report.get(key,0)) for report in reports) for key in ['tests','failures','errors','skipped']};counts['suites']=len(reports)
 assert counts==summary['builds'][java]['junit']==dict(tests=1222,failures=0,errors=0,skipped=0,suites=118)
 assert 'BUILD SUCCESS' in (base/java/'verify.log').read_text()
 assert sha(base/java/'old-ProtocolMailboxHub.class')!=sha(base/java/'new-ProtocolMailboxHub.class')
 assert summary['jar_comparison'][java]['changed_entries']==['dev/stargenesis/sim/ProtocolMailboxHub.class']
 assert summary['jar_comparison'][java]['current_sha256']==summary['builds'][java]['plugin_sha256']
report=ET.parse(base/'baseline/TEST-dev.stargenesis.sim.ProtocolMailboxLifecycleTest.xml').getroot()
assert [int(report.get(k,0)) for k in ['tests','failures','errors','skipped']]==[6,2,0,0]
assert {case.get('name') for case in report.findall('testcase') if case.find('failure') is not None}=={'cumulativePermissionsStayBoundedWithoutLosingEarlierGrantsOrPendingMessages','fullQueueRejectionDoesNotCreateAPhantomRecipientOrPreventRetirement'}
reports=[ET.parse(p).getroot() for p in (base/'focused').glob('TEST-*.xml')]
assert sum(int(r.get('tests')) for r in reports)==19
assert all(all(int(r.get(k,0))==0 for k in ['failures','errors','skipped']) for r in reports)
assert summary['initial_baseline_tests']==6 and summary['initial_baseline_failures']==2 and summary['new_java_tests']==7 and summary['focused_tests']==19
assert 'Ran 32 tests' in (base/'python.log').read_text() and '\nOK\n' in (base/'python.log').read_text()
assert (base/'boundaries.log').read_text().startswith('PASS:')
old=dict(excess_grant_rejected=False,grants_recoverable=False,full_rejected=True,phantom_recipient=True,recipient_retired=False)
new=dict(excess_grant_rejected=True,grants_recoverable=True,full_rejected=True,phantom_recipient=False,recipient_retired=True)
assert json.loads((base/'boundary-old.json').read_text())==old
for version in ['new','new25']:assert json.loads((base/f'boundary-{version}.json').read_text())==new
comparison=json.loads((base/'trace-comparison.json').read_text());assert len(comparison)==24
for filename,digest in comparison.items():
 for version in ['old','new','new25']:assert sha(base/('trace-'+version)/filename)==digest
mailbox=json.loads(subprocess.check_output([sys.executable,'-B',str(base/'review_mailboxes.py'),str(base)],text=True))
assert mailbox==summary['mailbox_audit']==json.loads((base/'independent-mailboxes.json').read_text())
runtime=json.loads(subprocess.check_output([sys.executable,'-B',str(base/'review_chips.py'),str(base)],text=True))
assert runtime==summary['runtime_audit']==json.loads((base/'independent-runtime.json').read_text())
for record in summary['runtime']:
 kind=record['kind'];result=json.loads((base/kind/'result.json').read_text())
 assert result['passed'] and result['lifecycle']=='completed' and len(result['checks'])==record['checks']==26 and all(result['checks'].values())
 assert result['plugin_sha256']==summary['builds']['java21']['plugin_sha256']
 assert result['script_sha256']==sha(base/'source/scripts/protocol_chip_menu_smoke.mjs')
 assert result['server_log_sha256']==sha(base/kind/'server.log')
 assert result['command_log_sha256']==sha(base/kind/'commands.log')
 assert 'allow-real-settlement: false' in (base/kind/'config.yml').read_text()
measurements=json.loads((base/'measurement.json').read_text());assert measurements==summary['measurements']
for operation,fixture in [('acknowledge','none'),('drain','none'),('advance','none'),('advance','mixed'),('advance','all')]:
 for version in ['old','new']:
  samples=[]
  for cycle in range(3):
   result=json.loads((base/f'bench-{operation}-{fixture}-{cycle}-{version}.json').read_text())
   assert result['operation']==operation and result['warmup']==1000 and result['iterations']==300 and len(result['samples'])==5
   assert [s['round'] for s in result['samples']]==list(range(5))
   assert all(s['ns_per_operation']>0 and s['bytes_per_operation']>=0 for s in result['samples'])
   samples.extend(result['samples'])
  expected={key:statistics.median(s[key] for s in samples) for key in ['ns_per_operation','bytes_per_operation']}
  assert measurements['results'][operation+'-'+fixture][version]==expected
for path in ['build-commands.json','auxiliary-commands.json','probe-commands.json','runtime-commands.json']:
 assert all(record['exit_code']==0 for record in json.loads((base/path).read_text()))
assert summary['cleanup']['all_observed_processes_exited']
print(json.dumps(dict(passed=True,files=len(summary['files']),maven_per_jdk=1222,focused=19,mailbox=mailbox,runtime=runtime,benchmark_jvms=30,raw_measurement_rounds=150,recorded_exited_processes=len(summary['cleanup']['observed_pids'])),ensure_ascii=False,indent=2))
