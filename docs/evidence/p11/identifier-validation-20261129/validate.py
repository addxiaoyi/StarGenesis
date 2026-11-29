import hashlib,json,os,zipfile
from run import ROOT,WORK,run
sha=lambda b:hashlib.sha256(b).hexdigest()
assert json.loads((WORK/'build-sequence-command.json').read_text())['exit_code']==0
for label,jdk in [('java21','/usr/lib/jvm/java-21-openjdk-amd64'),('java25','/opt/java/zulu25')]:
 classpath=str(WORK/label/'plugin.jar')+':'+str(WORK/'probe-classes')
 run(label+'-documents',[jdk+'/bin/java','-Xmx256m','-cp',classpath,'DesignCodecAllocationProbe','verify',str(WORK/'inputs'),str(WORK/(label+'-documents'))])
 run(label+'-model',[jdk+'/bin/java','-Xmx256m','-cp',classpath,'DesignValidationProbe',str(WORK/'model-cases.json'),str(WORK/(label+'-model.json'))])
 env=os.environ.copy();env.update(SGDESIGN_JAVA=jdk+'/bin/java',SGDESIGN_VALIDATOR_JAR=str(WORK/label/'plugin.jar'))
 run(label+'-interop',['node','--test','scripts/design_exchange_interop.test.mjs'],env)
for label in ['java21','java25']:
 assert json.loads((WORK/(label+'-model.json')).read_text())==json.loads((WORK/'baseline-model.json').read_text())
 expected=json.loads((WORK/'baseline-documents/results.json').read_text());assert json.loads((WORK/(label+'-documents/results.json')).read_text())==expected
 for name,result in expected.items():
  if result['accepted']:assert (WORK/(label+'-documents')/(name+'.json')).read_bytes()==(WORK/'baseline-documents'/(name+'.json')).read_bytes()
env=os.environ.copy();env.update(SGDESIGN_JAVA='/usr/lib/jvm/java-21-openjdk-amd64/bin/java',SGDESIGN_VALIDATOR_JAR=str(WORK/'java21/plugin.jar'))
run('organization-signing',['node','--test','scripts/organization_signer.test.mjs'],env)
artifacts={}
for label,path in [('baseline',WORK/'baseline.jar'),('java21',WORK/'java21/plugin.jar'),('java25',WORK/'java25/plugin.jar')]:
 with zipfile.ZipFile(path) as jar:entries={n:sha(jar.read(n)) for n in jar.namelist()}
 artifacts[label]=dict(sha256=sha(path.read_bytes()),entries=entries)
old,new=artifacts['baseline']['entries'],artifacts['java21']['entries']
changed=sorted(n for n in old.keys()&new.keys() if old[n]!=new[n]);assert old.keys()==new.keys()
assert changed==['dev/stargenesis/api/design/DesignId.class','dev/stargenesis/design/Checks.class'],changed
(WORK/'artifacts.json').write_text(json.dumps(artifacts,indent=2)+'\n')
model=json.loads((WORK/'baseline-model.json').read_text())
report=dict(document_cases=len(expected),accepted_documents=sum(r['accepted'] for r in expected.values()),model_cases=len(model),accepted_models=sum(r['accepted'] for r in model.values()),exact_bytes_and_errors_equal=True,changed_java21_entries=changed)
(WORK/'validation.json').write_text(json.dumps(report,indent=2)+'\n');print(json.dumps(report),flush=True)
