"""Portable byte/replay/sample audit. Does not rerun Java builds, benchmarks, or servers."""
from pathlib import Path
import hashlib,json,statistics,subprocess,sys,tarfile,xml.etree.ElementTree as ET
base=Path(sys.argv[1]).resolve();summary=json.loads(base.with_suffix('.json').read_text())
def sha(path):return hashlib.sha256(path.read_bytes()).hexdigest()
prefix='docs/evidence/p8/'+base.name+'/'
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
 counts={key:sum(int(r.get(key,0)) for r in reports) for key in ['tests','failures','errors','skipped']};counts['suites']=len(reports)
 assert counts==summary['builds'][java]['junit']==dict(tests=1230,failures=0,errors=0,skipped=0,suites=120)
 assert 'BUILD SUCCESS' in (base/java/'verify.log').read_text()
 diff=summary['jar_comparison'][java];assert len(diff['changed_entries'])==10 and diff['nested_disassemblies_identical']==9
 assert diff['current_sha256']==summary['builds'][java]['plugin_sha256']
 for path in (base/java/'disassembly').glob('old-*.log'):
  assert path.read_bytes()==path.with_name(path.name.replace('old-','new-',1)).read_bytes()
 assert len(list((base/java/'disassembly').glob('old-*.log')))==9
reports=[ET.parse(p).getroot() for p in (base/'focused').glob('TEST-*.xml')]
assert sum(int(r.get('tests')) for r in reports)==summary['focused_tests']==36
assert all(all(int(r.get(k,0))==0 for k in ['failures','errors','skipped']) for r in reports)
assert summary['new_java_tests']==8
assert 'Ran 32 tests' in (base/'python.log').read_text() and '\nOK\n' in (base/'python.log').read_text()
assert (base/'boundaries.log').read_text().startswith('PASS:')
comparison=json.loads((base/'trace-comparison.json').read_text());assert len(comparison)==32
for name,digest in comparison.items():
 for version in ['old','new','new25']:assert sha(base/('trace-'+version)/name)==digest
independent=json.loads(subprocess.check_output([sys.executable,'-B',str(base/'review_arena.py'),str(base)],text=True))
assert independent==summary['independent_review']==json.loads((base/'independent-review.json').read_text())
assert independent['independently_rehashed_checkpoints']==78 and independent['checked_views']==36
for record in summary['runtime']:
 kind=record['kind'];raw=json.loads((base/kind/'result.json').read_text())
 assert raw['passed'] and raw['lifecycle']=='completed' and not raw.get('error') and not raw.get('cleanup_error')
 assert all(raw['checks'].values()) and len(raw['checks'])==record['checks']==43
 assert raw['plugin_sha256']==summary['builds']['java21']['plugin_sha256']
 assert raw['script_sha256']==sha(base/'source/scripts/arena_match_recovery_smoke.mjs')
 assert raw['server_log_sha256']==sha(base/kind/'server.log') and raw['command_log_sha256']==sha(base/kind/'commands.log')
 lives=raw['lifecycles'];assert len(lives)==record['lifecycles']==4 and all(life['ready'] for life in lives)
 assert sum(life['signal']=='SIGKILL' for life in lives)==3 and sum(life['exit_code']==0 for life in lives)==1
 assert 'allow-real-settlement: false' in (base/kind/'config.yml').read_text()
 assert json.loads((base/kind/'final-directory.json').read_text())=={'room_files':[]}
 server=(base/kind/'server.log').read_text();assert server.count('Arena turn timeout was not committed for')>=3
 assert 'Could not pass event' not in server and 'Unhandled exception executing command' not in server
measurements=json.loads((base/'measurement.json').read_text());assert measurements==summary['measurements']
for fixture in ['starter','dense']:
 for operation in ['snapshot','copy','pending','timeout']:
  warmup,iterations=(30000,10000) if operation=='snapshot' else (1500,500)
  for version in ['old','new']:
   samples=[]
   for cycle in range(3):
    raw=json.loads((base/f'bench-{fixture}-{operation}-{cycle}-{version}.json').read_text())
    assert raw['fixture']==fixture and raw['operation']==operation and raw['warmup']==warmup and raw['iterations']==iterations
    assert len(raw['samples'])==5 and [s['round'] for s in raw['samples']]==list(range(5))
    assert all(s['ns_per_operation']>0 and s['bytes_per_operation']>=0 for s in raw['samples'])
    samples.extend(raw['samples'])
   expected={key:statistics.median(s[key] for s in samples) for key in ['ns_per_operation','bytes_per_operation']}
   assert measurements['results'][fixture+'-'+operation][version]==expected
for name in ['build-commands.json','auxiliary-commands.json','probe-commands.json','runtime-commands.json']:
 assert all(r['exit_code']==0 for r in json.loads((base/name).read_text()))
assert summary['cleanup']['all_observed_processes_exited']
print(json.dumps(dict(passed=True,files=len(summary['files']),maven_per_jdk=1230,focused=36,independent=independent,benchmark_jvms=48,raw_measurement_rounds=240,recorded_exited_processes=len(summary['cleanup']['observed_pids'])),ensure_ascii=False,indent=2))
