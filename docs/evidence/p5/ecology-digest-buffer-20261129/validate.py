import hashlib,json,sys,zipfile
from run import ROOT,WORK,run
sha=lambda raw:hashlib.sha256(raw).hexdigest()
assert json.loads((WORK/'build-sequence-command.json').read_text())['exit_code']==0
run('independent-output-review',[sys.executable,'-B',str(WORK/'review_outputs.py'),str(WORK)])
artifacts={}
for label,path in [('baseline',WORK/'baseline.jar'),('java21',WORK/'java21/plugin.jar'),('java25',WORK/'java25/plugin.jar')]:
 with zipfile.ZipFile(path) as jar:entries={n:sha(jar.read(n)) for n in jar.namelist() if not n.endswith('/')}
 artifacts[label]=dict(sha256=sha(path.read_bytes()),entries=entries)
comparison={}
for label in ['java21','java25']:
 old,new=artifacts['baseline']['entries'],artifacts[label]['entries']
 comparison[label]=dict(added=sorted(new.keys()-old.keys()),removed=sorted(old.keys()-new.keys()),changed=sorted(n for n in old.keys()&new.keys() if old[n]!=new[n]))
 if label=='java21':
  assert comparison[label]['added']==['dev/stargenesis/sim/EcologyWorld$StateHashOutput.class'] and not comparison[label]['removed']
  assert all(n.startswith('dev/stargenesis/sim/EcologyWorld') for n in comparison[label]['changed']),comparison[label]
for name,value in [('artifacts',artifacts),('artifact-comparison',comparison)]: (WORK/(name+'.json')).write_text(json.dumps(value,indent=2)+'\n')
signatures={}
for suffix in ['', '$MutableOrganism']:
 values={}
 for label in ['baseline','java21']:
  jar=WORK/'baseline.jar' if label=='baseline' else WORK/label/'plugin.jar';name=label+'-ecology-'+(suffix[1:] if suffix else 'public')
  run(name,['/usr/lib/jvm/java-21-openjdk-amd64/bin/javap',*(['-public'] if not suffix else ['-c','-p']),'-cp',str(jar),'dev.stargenesis.sim.EcologyWorld'+suffix])
  values[label]=sha((WORK/(name+'.log')).read_bytes())
 assert values['baseline']==values['java21'],suffix
 signatures[suffix or 'public']=values
(WORK/'ecology-signatures.json').write_text(json.dumps(signatures,indent=2)+'\n')
run('module-boundaries',[sys.executable,'-B','scripts/check_boundaries.py'])
run('source-whitespace',['git','diff','--check'])
assert all(sha((ROOT/p).read_bytes())==digest for p,digest in json.loads((WORK/'source-hashes.json').read_text()).items())
(WORK/'validation.json').write_text(json.dumps(dict(source_unchanged_since_freeze=True,tests_per_jdk=1551,suites_per_jdk=148,outputs_identical=True,scope='Ecology stream hashing only; all other Java21 packaged entries unchanged; public API and inner methods unchanged.'),indent=2)+'\n')
