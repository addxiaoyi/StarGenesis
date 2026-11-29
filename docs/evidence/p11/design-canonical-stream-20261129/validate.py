import hashlib,json,os,sys,zipfile
from run import ROOT,WORK,run
sha=lambda raw:hashlib.sha256(raw).hexdigest()
assert json.loads((WORK/'build-sequence-command.json').read_text())['exit_code']==0
expected=json.loads((WORK/'baseline-results/results.json').read_text())
for label in ['java21','java25']:
 actual=json.loads((WORK/(label+'-results/results.json')).read_text());assert actual==expected,label
 for name,result in expected.items():
  if result['accepted']:assert (WORK/(label+'-results')/(name+'.json')).read_bytes()==(WORK/'baseline-results'/(name+'.json')).read_bytes()
 assert json.loads((WORK/label/'build.json').read_text())['junit']==dict(tests=1547,failures=0,errors=0,skipped=0,suites=147)
artifacts={}
for label,path in [('baseline',WORK/'baseline.jar'),('java21',WORK/'java21/plugin.jar'),('java25',WORK/'java25/plugin.jar')]:
 with zipfile.ZipFile(path) as jar:entries={n:sha(jar.read(n)) for n in jar.namelist() if n.startswith('dev/stargenesis/') and '/internal/' not in n and n.endswith('.class')}
 artifacts[label]=dict(sha256=sha(path.read_bytes()),entries=entries)
comparison={}
for label in ['java21','java25']:
 old,new=artifacts['baseline']['entries'],artifacts[label]['entries']
 comparison[label]=dict(added=sorted(new.keys()-old.keys()),removed=sorted(old.keys()-new.keys()),changed=sorted(n for n in old.keys()&new.keys() if old[n]!=new[n]))
 if label=='java21':
  assert not comparison[label]['added'] and not comparison[label]['removed']
  assert all(n.startswith('dev/stargenesis/design/DesignCodec') for n in comparison[label]['changed'])
for name,value in [('artifacts',artifacts),('artifact-comparison',comparison)]: (WORK/(name+'.json')).write_text(json.dumps(value,indent=2)+'\n')
signatures={}
for suffix in ['', '$1', '$LegacyArena', '$MigrationResult']:
 values={}
 for label in ['baseline','java21']:
  jar=WORK/'baseline.jar' if label=='baseline' else WORK/label/'plugin.jar'
  name=label+'-codec-'+(suffix[1:] if suffix else 'public')
  run(name,['/usr/lib/jvm/java-21-openjdk-amd64/bin/javap',*(['-public'] if not suffix else ['-c','-p']),'-cp',str(jar),'dev.stargenesis.design.DesignCodec'+suffix])
  values[label]=sha((WORK/(name+'.log')).read_bytes())
 assert values['baseline']==values['java21'],suffix
 signatures[suffix or 'public']=values
(WORK/'codec-signatures.json').write_text(json.dumps(signatures,indent=2)+'\n')
run('module-boundaries',[sys.executable,'-B','scripts/check_boundaries.py'])
env=os.environ.copy();env.update(SGDESIGN_JAVA='/usr/lib/jvm/java-21-openjdk-amd64/bin/java',SGDESIGN_VALIDATOR_JAR=str(WORK/'java21/plugin.jar'))
run('organization-signing',['node','--test','scripts/organization_signer.test.mjs'],env)
run('source-whitespace',['git','diff','--check'])
assert all(sha((ROOT/p).read_bytes())==digest for p,digest in json.loads((WORK/'source-hashes.json').read_text()).items())
result=dict(cases=len(expected),accepted=sum(r['accepted'] for r in expected.values()),rejected=sum(not r['accepted'] for r in expected.values()),exact_bytes_and_errors_equal=True,tests_per_jdk=1547,suites_per_jdk=147,changed_java21_classes=comparison['java21']['changed'],source_unchanged_since_freeze=True)
(WORK/'validation.json').write_text(json.dumps(result,indent=2)+'\n');print(json.dumps(result),flush=True)
