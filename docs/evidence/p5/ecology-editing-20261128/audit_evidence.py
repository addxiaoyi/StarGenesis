"""Independently rehash ecology states and verify editing/migration invariants from archived bytes."""
from pathlib import Path
import hashlib,importlib.util,json,sys,tarfile,xml.etree.ElementTree as ET
root=Path(sys.argv[1]).resolve() if len(sys.argv)>1 else Path(__file__).resolve().parent
manifest=root.with_suffix('.json')
sha=lambda data:hashlib.sha256(data).hexdigest()
if manifest.exists():
 m=json.loads(manifest.read_text())
 assert m['file_count']==len(m['files'])
 for name,record in m['files'].items():
  assert not Path(name).is_absolute() and '..' not in Path(name).parts
  raw=(root/name).read_bytes();assert len(raw)==record['bytes'] and sha(raw)==record['sha256'],name
 for path,digest in m['source_sha256'].items():assert sha((root/'source'/path).read_bytes())==digest,path
spec=importlib.util.spec_from_file_location('ecology_review',root/'ecology_review.py');review=importlib.util.module_from_spec(spec);spec.loader.exec_module(review)
checked={}
def decode(path):
 key=str(path.relative_to(root));checked[key]=review.ecology(path.read_bytes());return checked[key]
def player(path,owner):
 raw=path.read_bytes();assert sha(raw[:-32])==raw[-32:].hex()
 data=review.Reader(raw[:-32]);assert (data.number('>I'),data.number('>I'))==(0x53475053,1)
 assert data.identity()==owner
 def utf():return data.take(data.number('>H')).decode('utf8')
 assert utf()=='ecology';fields={}
 for _ in range(data.number('>i')):
  key=utf();fields[key]=data.take(data.number('>i'))
 data.end();assert set(fields)=={'ecosystem-checkpoint-v4'}
 value=review.ecology(fields['ecosystem-checkpoint-v4']);checked[str(path.relative_to(root))]=value;return value
stable_fields=['world_id','seed','tick','population','founders','births','deaths','nutrient','waste','energy_baseline','available_energy','energy_input','organism_energy','heat','food_consumed','decomposed','organisms','cells','conserved_matter','conserved_energy']
def verify_migration(before,after):
 for key in stable_fields:assert before[key]==after[key],key
 assert before['species']==[] and before['inventory']==[] and before['initial_inventory']==[]
 assert len(after['species'])==5 and after['initial_inventory']==after['inventory']==[0]*5
 assert before['state_hash']!=after['state_hash']
for label in ['baseline','java21','java25']:
 rows=[json.loads(line) for line in (root/label/'probe.ndjson').read_text().splitlines()]
 assert len(rows)==2 and rows[0]['lifespan_boundary_recoverable']==(label!='baseline') and rows[1]['terminal_catalog_migrated']==(label!='baseline')
 fixture=root/label/'fixtures'
 states={p.name:decode(p) for p in fixture.glob('*.checkpoint')}
 for name in ['aged.checkpoint','terminal-legacy.checkpoint','boundary.checkpoint']:
  assert (fixture/name).read_bytes()==(root/'baseline/fixtures'/name).read_bytes()
 aged,boundary=states['aged.checkpoint'],states['boundary.checkpoint']
 assert aged['tick']==boundary['tick']==6
 assert aged['organisms'][0]['age']==boundary['organisms'][0]['age']==6
 assert aged['organisms'][0]['genome'][2]==8 and boundary['organisms'][0]['genome'][2]==7
 if label!='baseline':
  assert (fixture/'boundary.checkpoint').read_bytes()==(fixture/'repeated.checkpoint').read_bytes()
  verify_migration(states['terminal-legacy.checkpoint'],states['terminal-migrated.checkpoint'])
  assert states['terminal-migrated.checkpoint']['tick']==3000
  assert (fixture/'terminal-migrated.checkpoint').read_bytes()==(root/'java21/fixtures/terminal-migrated.checkpoint').read_bytes()
for label in ['java21','java25']:
 with tarfile.open(root/label/'reports.tar.gz') as archive:
  reports=[ET.fromstring(archive.extractfile(member).read()) for member in archive.getmembers() if member.name.endswith('.xml') and '/TEST-' in member.name]
 counts={key:sum(int(r.get(key,0)) for r in reports) for key in ['tests','failures','errors','skipped']};counts['suites']=len(reports)
 assert counts=={'tests':1215,'failures':0,'errors':0,'skipped':0,'suites':117}
 assert counts==json.loads((root/label/'build.json').read_text())['junit']
baseline=ET.parse(root/'baseline/TEST-dev.stargenesis.sim.EcologyEditingBoundaryTest.xml').getroot()
assert [int(baseline.get(k,0)) for k in ['tests','failures','errors','skipped']]==[4,2,1,0]
expected_base={'initial':(0,3),'edited':(0,3),'declined':(1,2),'before-extinction':(1,2),'extinct':(2,0),'recovered':(2,0),'reset':(0,3),'reset-step':(1,3)}
expected_edit={'aged-input','terminal-input','lifespan-floor','lifespan-repeat','terminal-migrated','lifespan-recovered','terminal-recovered','aged-next-step'}
for kind in ['paper','folia']:
 run=json.loads((root/(kind+'-runtime.json')).read_text());assert run['passed'] and run['lifecycle']=='completed' and run['editing_boundaries']
 assert len(run['checks'])==27 and all(run['checks'].values())
 assert run['plugin_sha256']==json.loads((root/'java21/build.json').read_text())['plugin_sha256']
 assert len(run['lifecycles'])==3 and all(r['signal']=='SIGKILL' for r in run['lifecycles'][:2]) and run['lifecycles'][2]['exit_code']==0
 assert set(run['checkpoints'])==set(expected_base) and set(run['editing_checkpoints'])==expected_edit
 for name,digest in run['checkpoints'].items():
  p=root/('runtime-'+kind)/'checkpoints'/(name+'.state');assert sha(p.read_bytes())==digest
  snapshot=player(p,run['owners'][0]);assert (snapshot['tick'],snapshot['population'])==expected_base[name]
  assert p.read_bytes()==(root/'runtime-paper/checkpoints'/p.name).read_bytes()
 edits={}
 for name,record in run['editing_checkpoints'].items():
  p=root/('runtime-'+kind)/'editing-checkpoints'/(name+'.state');assert sha(p.read_bytes())==record['sha256']
  edits[name]=player(p,record['owner'])
  assert p.read_bytes()==(root/'runtime-paper/editing-checkpoints'/p.name).read_bytes()
 for name in ['lifespan-repeat','lifespan-recovered']:assert edits[name]==edits['lifespan-floor']
 assert edits['lifespan-floor']['organisms'][0]['age']==6 and edits['lifespan-floor']['organisms'][0]['genome'][2]==7
 assert edits['aged-next-step']['tick']==7 and all(o['id']!=0 for o in edits['aged-next-step']['organisms'])
 assert edits['aged-next-step']['deaths']==edits['lifespan-floor']['deaths']+1
 assert edits['aged-next-step']['conserved_matter']==edits['lifespan-floor']['conserved_matter']
 verify_migration(edits['terminal-input'],edits['terminal-migrated'])
 assert edits['terminal-migrated']==edits['terminal-recovered']
 for name in ['aged.checkpoint','terminal-legacy.checkpoint']:decode(root/('runtime-'+kind)/'editing-fixtures'/name)
print(json.dumps({'independently_rehashed_checkpoints':len(checked),'junit_per_jdk':1215,'baseline_regressions':{'tests':4,'failures':2,'errors':1},'runtime_checks_per_server':27,'matching_runtime_checkpoint_pairs':16,'migration_keeps_all_population_matter_energy_counters':True,'source_hashes':len(m['source_sha256']) if manifest.exists() else None,'archive_file_count':m['file_count'] if manifest.exists() else None},indent=2))
