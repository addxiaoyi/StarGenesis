"""Verify archived bytes, actual JUnit reports, raw allocation samples and independent ecology invariants."""
import hashlib,importlib.util,json,statistics,sys,tarfile,xml.etree.ElementTree as ET
from pathlib import Path
manifest=Path(sys.argv[1]).resolve() if len(sys.argv)>1 else Path(__file__).resolve().parent.with_suffix('.json')
root=manifest.with_suffix('');m=json.loads(manifest.read_text())
sha=lambda data:hashlib.sha256(data).hexdigest()
for name,record in m['files'].items():
 path=root/name
 assert path.is_relative_to(root) and '..' not in Path(name).parts
 data=path.read_bytes();assert sha(data)==record['sha256'] and len(data)==record['bytes'],name
assert len(m['files'])==m['file_count']
for path,digest in m['source_sha256'].items():assert sha((root/'source'/path).read_bytes())==digest,path
for label in ['java21','java25']:
 with tarfile.open(root/label/'reports.tar.gz') as archive:
  reports=[ET.fromstring(archive.extractfile(member).read()) for member in archive.getmembers() if member.name.endswith('.xml') and '/TEST-' in member.name]
 counts={key:sum(int(report.get(key,0)) for report in reports) for key in ['tests','failures','errors','skipped']};counts['suites']=len(reports)
 assert counts==m['builds'][label]['junit']=={'tests':1209,'failures':0,'errors':0,'skipped':0,'suites':115}
report=ET.parse(root/'baseline/regression.xml').getroot()
assert [int(report.get(key,0)) for key in ['tests','failures','errors','skipped']]==[6,0,4,0]
for fixture in ['idle','history']:
 for label in ['baseline','java21']:
  for operation in ['snapshot','resume','step']:
   rows=[json.loads(line) for path in (root/label).glob(fixture+'-'+operation+'-*.ndjson') for line in path.read_text().splitlines()]
   samples=[row for row in rows if row.get('operation')==operation];assert len(samples)==15
   expected=m['measurement'][fixture][label][operation]
   assert statistics.median(row['ns_per_op'] for row in samples)==expected['median_ns_per_op']
   assert statistics.median(row['bytes_per_op'] for row in samples)==expected['median_bytes_per_op']
   assert all(row['input_sha256']==sha((root/'inputs'/(fixture+'.checkpoint')).read_bytes()) for row in rows if 'input_sha256' in row)
spec=importlib.util.spec_from_file_location('ecology_review',root/'ecology_review.py');review=importlib.util.module_from_spec(spec);spec.loader.exec_module(review)
checked={}
for label in ['baseline','java21','java25']:
 states=[json.loads(line) for line in (root/label/'lifecycle.ndjson').read_text().splitlines()]
 assert [row['saved'] for row in states]==([True,False,False,False] if label=='baseline' else [True]*4)
 legacy=[json.loads(line) for line in (root/label/'legacy.ndjson').read_text().splitlines()]
 assert [(row['version'],row['tick'],row['migrated']) for row in legacy]==[(v,t,label!='baseline' or t==0) for t in [0,1,3] for v in [1,2,3]]
 for name in ['snapshot-0.txt','snapshot-1.txt','snapshot-2.txt','snapshot-3.txt','step-1.txt','step-2.txt','step-3.txt']:
  assert (root/label/'lifecycle'/name).read_bytes()==(root/'baseline/lifecycle'/name).read_bytes()
 for p in (root/label/'legacy').glob('*.legacy'):assert p.read_bytes()==(root/'baseline/legacy'/p.name).read_bytes()
 for folder in ['legacy','lifecycle']:
  for p in (root/label/folder).glob('*.checkpoint'):
   checked[str(p.relative_to(root))]=review.ecology(p.read_bytes())
   if label=='java25':assert p.read_bytes()==(root/'java21'/folder/p.name).read_bytes()
expected_checks={'initial_population_has_three_founders','failed_step_preserves_population_and_saved_bytes','retry_commits_founder_death_without_any_birth','declining_population_reopens_without_changing_state','extinction_is_persisted_with_correct_totals','terminal_retry_cannot_change_checkpoint','clients_online_at_ecology_crash','owned_process_crash_preserves_terminal_bytes','terminal_state_is_readable_after_restart','recovered_terminal_retry_is_unchanged','reset_starts_a_fresh_ecosystem','reset_can_advance_and_save','peer_state_is_unchanged','real_settlement_remains_disabled','owned_lifecycles_exit'}
expected_states={'initial':(0,3),'edited':(0,3),'declined':(1,2),'before-extinction':(1,2),'extinct':(2,0),'recovered':(2,0),'reset':(0,3),'reset-step':(1,3)}
for kind in ['paper','folia']:
 record=json.loads((root/(kind+'-runtime.json')).read_text());assert record['passed'] and record['lifecycle']=='completed'
 assert set(record['checks'])==expected_checks and all(record['checks'].values())
 assert record['plugin_sha256']==m['builds']['java21']['plugin_sha256']
 assert len(record['lifecycles'])==2 and record['lifecycles'][0]['signal']=='SIGKILL' and record['lifecycles'][1]['exit_code']==0
 assert set(record['checkpoints'])==set(expected_states)
 for name,digest in record['checkpoints'].items():
  p=root/('runtime-'+kind)/'checkpoints'/(name+'.state');raw=p.read_bytes();assert sha(raw)==digest and sha(raw[:-32])==raw[-32:].hex()
  data=review.Reader(raw[:-32]);assert (data.number('>I'),data.number('>I'))==(0x53475053,1)
  assert data.identity()==record['owners'][0]
  def utf():return data.take(data.number('>H')).decode('utf8')
  assert utf()=='ecology';fields={}
  for _ in range(data.number('>i')):
   key=utf();fields[key]=data.take(data.number('>i'))
  data.end();snapshot=review.ecology(fields['ecosystem-checkpoint-v4'])
  assert (snapshot['tick'],snapshot['population'])==expected_states[name]
  checked[str(p.relative_to(root))]=snapshot
  assert raw==(root/'runtime-paper/checkpoints'/(name+'.state')).read_bytes()
 assert (root/('runtime-'+kind)/'checkpoints/extinct.state').read_bytes()==(root/('runtime-'+kind)/'checkpoints/recovered.state').read_bytes()
 assert (root/('runtime-'+kind)/'checkpoints/initial.state').read_bytes()==(root/('runtime-'+kind)/'checkpoints/reset.state').read_bytes()
assert len(checked)==46
print(json.dumps({'archive_files':len(m['files']),'source_hashes':len(m['source_sha256']),'independent_ecology_checkpoints':len(checked),'junit_per_jdk':1209,'retained_baseline_errors':4,'runtime_checks_per_server':15,'raw_measurement_medians_verified':True,'scope':'Rechecks archived evidence; does not rerun JVMs or independently reproduce elapsed timing.'},indent=2))
