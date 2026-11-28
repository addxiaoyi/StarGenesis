from pathlib import Path
import json,hashlib,struct,importlib.util,zipfile
root=Path(__file__).resolve().parent
spec=importlib.util.spec_from_file_location('ecology_review',root/'ecology_review.py'); review=importlib.util.module_from_spec(spec);spec.loader.exec_module(review)
sha=lambda b:hashlib.sha256(b).hexdigest()
results={'lifecycle':{},'legacy':{},'runtime':{},'changed_jar_entries':{}}
for name in ['snapshot-0.txt','snapshot-1.txt','snapshot-2.txt','snapshot-3.txt','step-1.txt','step-2.txt','step-3.txt']:
 data=(root/'baseline/lifecycle'/name).read_bytes()
 for label in ['java21','java25']:assert data==(root/label/'lifecycle'/name).read_bytes(),(label,name)
for label in ['baseline','java21','java25']:
 records=[json.loads(line) for line in (root/label/'lifecycle.ndjson').read_text().splitlines()]
 assert [r['saved'] for r in records]==([True,False,False,False] if label=='baseline' else [True]*4)
 results['lifecycle'][label]={p.name:review.ecology(p.read_bytes()) for p in (root/label/'lifecycle').glob('*.checkpoint')}
 legacy_records=[json.loads(line) for line in (root/label/'legacy.ndjson').read_text().splitlines()]
 assert len(legacy_records)==9 and all(r['migrated']==(label!='baseline' or r['tick']==0) for r in legacy_records)
 results['legacy'][label]={p.name:review.ecology(p.read_bytes()) for p in (root/label/'legacy').glob('*.checkpoint')}
 for p in (root/label/'legacy').glob('*.legacy'):assert p.read_bytes()==(root/'baseline/legacy'/p.name).read_bytes()
for label in ['java21','java25']:
 for p in (root/label/'lifecycle').glob('*.checkpoint'):assert p.read_bytes()==(root/'java21/lifecycle'/p.name).read_bytes()
 for p in (root/label/'legacy').glob('*.checkpoint'):assert p.read_bytes()==(root/'java21/legacy'/p.name).read_bytes()
 with zipfile.ZipFile(root/'baseline'/(label+'.jar')) as old,zipfile.ZipFile(root/label/'plugin.jar') as new:
  assert set(old.namelist())==set(new.namelist())
  changes=[n for n in old.namelist() if old.read(n)!=new.read(n)]
  assert all(n.startswith(('dev/stargenesis/sim/EcologyWorld','dev/stargenesis/sim/EcologyCheckpointCodec','dev/stargenesis/paper/EcologySession')) and n.endswith('.class') for n in changes),changes
  results['changed_jar_entries'][label]=changes
for kind in ['paper','folia']:
 run=json.loads((root/(kind+'-runtime.json')).read_text())
 assert run['passed'] and len(run['checks'])==15 and all(run['checks'].values())
 assert run['plugin_sha256']==sha((root/'java21/plugin.jar').read_bytes())
 states={}
 for name,expected in run['checkpoints'].items():
  raw=(root/('runtime-'+kind)/'checkpoints'/(name+'.state')).read_bytes();assert sha(raw)==expected
  assert sha(raw[:-32])==raw[-32:].hex()
  data=review.Reader(raw[:-32]);assert data.number('>I')==0x53475053 and data.number('>I')==1
  assert data.identity()==run['owners'][0]
  def utf():return data.take(data.number('>H')).decode('utf8')
  assert utf()=='ecology';fields={}
  for _ in range(data.number('>i')):
   key=utf();fields[key]=data.take(data.number('>i'))
  data.end();states[name]=review.ecology(fields['ecosystem-checkpoint-v4'])
  assert raw==(root/'runtime-paper/checkpoints'/(name+'.state')).read_bytes()
 expected_states={'initial':(0,3),'edited':(0,3),'declined':(1,2),'before-extinction':(1,2),'extinct':(2,0),'recovered':(2,0),'reset':(0,3),'reset-step':(1,3)}
 assert set(states)==set(expected_states)
 for name,(tick,population) in expected_states.items():assert (states[name]['tick'],states[name]['population'])==(tick,population)
 assert states['extinct']==states['recovered'] and states['initial']==states['reset']
 results['runtime'][kind]=states
(root/'independent-review.json').write_text(json.dumps(results,indent=2)+'\n')
print(json.dumps({'matching_engine_snapshots':4,'matching_complete_step_outputs':3,'independently_verified_v4_checkpoints':sum(len(v) for section in ['lifecycle','legacy','runtime'] for v in results[section].values()),'runtime_checks_per_server':15,'legacy_inputs_per_artifact':9,'review':str(root/'independent-review.json')},indent=2))
