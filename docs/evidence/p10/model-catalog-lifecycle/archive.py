from collections import Counter
from datetime import datetime, timezone
from pathlib import Path
import hashlib,json,re,shutil,subprocess,sys,zipfile
import xml.etree.ElementTree as ET

root=Path(__file__).resolve().parents[2];work=Path(__file__).resolve().parent
sys.path.insert(0,str(root/'scripts'));import build_release_candidate as builder
profiles=tuple(builder.PROFILES)
def read(p):return json.loads(p.read_text(encoding='utf-8-sig'))
def sha(data):return hashlib.sha256(data).hexdigest()
def cases(s):return Counter((c.get('classname'),c.get('name')) for c in s.findall('testcase'))
base=read(work/'base.json')['baseCommit']
assert subprocess.check_output(['git','rev-parse','HEAD'],cwd=root,text=True).strip()==base
inputs=read(work/'focused-21/source-hashes.json');negative=read(work/'negative-21/source-hashes.json')
assert len(inputs)==len(negative)==357 and inputs==read(work/'focused-25/source-hashes.json')==builder.build_input_hashes(root,profiles)
changes=read(work/'checks.json')['sourceSha256'];assert len(changes)==2
assert changes=={n:v for n,v in inputs.items() if negative[n]!=v}
parent=read(work/'parent-source-hashes.json')
with zipfile.ZipFile(work/'parent-source.zip') as z:
 assert {n:sha(z.read(n)) for n in z.namelist()}==parent
 for n in parent:
  parent_data=z.read(n).replace(b'\r\n',b'\n')
  assert subprocess.check_output(['git','show',base+':'+n],cwd=root).replace(b'\r\n',b'\n')==parent_data
  if n!='stargenesis-helstera/src/test/java/dev/stargenesis/helstera/HelsteraModelCatalogTest.java':
   assert (work/'negative-21/source'/n).read_bytes().replace(b'\r\n',b'\n')==parent_data
default_dir=root/'docs/evidence/p11/default-unit-closure'
default_inputs=read(default_dir/'runtime-21.json')['sourceInputs']
assert len(default_inputs)==327 and all(inputs[n]==v for n,v in default_inputs.items())
default_cases={};default_suites={};baseline_paths={}
for jdk in ('21','25'):
 all_cases=Counter();all_suites=set()
 for row in read(default_dir/'matrix.json')['batches']:
  if row['jdk']!=jdk:continue
  path=default_dir/row['label']/'reports.zip';baseline_paths[path.relative_to(root).as_posix()]=sha(path.read_bytes())
  with zipfile.ZipFile(path) as z:
   for n in z.namelist():
    s=ET.fromstring(z.read(n));all_cases.update(cases(s));all_suites.add(s.get('name'))
 assert sum(all_cases.values())==989 and len(all_suites)==111
 default_cases[jdk]=all_cases;default_suites[jdk]=all_suites
optional_baseline=Counter();optional_paths={}
for module in ('helstera','craftengine','cookery'):
 for path in (root/'docs/evidence/p11/closure-hardening-20261127/full-java21').glob('TEST-dev.stargenesis.'+module+'.*.xml'):
  s=ET.parse(path).getroot();optional_baseline.update(cases(s));optional_paths[path.relative_to(root).as_posix()]=sha(path.read_bytes())
assert sum(optional_baseline.values())==44 and len(optional_paths)==4
out=root/'docs/evidence/p10/model-catalog-lifecycle';out.mkdir(parents=True,exist_ok=False)
(out/'.gitattributes').write_text('* -text -whitespace\n',encoding='utf-8',newline='\n')
observed={};suites_by_label={};failed_cases=[]
deps=read(work/'focused-21/dependencies.json')
for label in ('negative-21','focused-21','focused-25'):
 src=work/label;result=read(src/'result.json');expected=negative if label=='negative-21' else inputs
 builder.verify_build_inputs(src/'source',profiles,expected)
 assert read(src/'source-hashes.json')==expected and read(src/'dependencies.json')==deps
 assert result['sourceUnchanged'] and result['dependenciesUnchanged']
 seen=Counter();suites=set();totals=dict(tests=0,failures=0,errors=0,skipped=0)
 reports=sorted((src/'reports').rglob('TEST-*.xml'))
 for path in reports:
  s=ET.parse(path).getroot();assert s.get('name') not in suites;suites.add(s.get('name'));seen.update(cases(s))
  for k in totals:totals[k]+=int(s.get(k,'0'))
  if label=='negative-21':failed_cases.extend((c.get('classname'),c.get('name')) for c in s.findall('testcase') if c.find('failure') is not None)
  properties={p.get('name'):p.get('value') for p in s.find('properties')}
  classpath=set(properties['surefire.test.class.path'].split(';'))
  # Every provider dependency observed on a classpath must be the verified locked JAR.
  for n in classpath:
   if any(part in n for part in ('helstera-api','cookery-api','craft-engine-core','craft-engine-bukkit')) and n.endswith('.jar'):
    assert n in deps['artifacts'] and sha(Path(n).read_bytes())==deps['artifacts'][n]
 assert result['tests']==totals and result['reports']==len(reports)
 if label=='negative-21':
  assert not result['passed'] and result['exitCode']!=0 and totals==dict(tests=2,failures=2,errors=0,skipped=0) and len(reports)==1
 else:
  assert result['passed'] and result['exitCode']==0 and totals==dict(tests=84,failures=0,errors=0,skipped=0) and len(reports)==9
 observed[label]=seen;suites_by_label[label]=suites
 target=out/label;target.mkdir()
 for n in ('result.json','source-hashes.json','dependencies.json','maven.log'):shutil.copy2(src/n,target/n)
 with zipfile.ZipFile(target/'reports.zip','x',zipfile.ZIP_DEFLATED) as z:
  for p in reports:z.write(p,p.relative_to(src/'reports').as_posix())
assert observed['focused-21']==observed['focused-25'] and observed['negative-21']<=observed['focused-21']
old=Counter({case:count for case,count in default_cases['21'].items() if case[0] in suites_by_label['focused-21']})+optional_baseline
assert sum(old.values())==70 and old<=observed['focused-21']
added=observed['focused-21']-old;assert sum(added.values())==14
combined={}
for jdk in ('21','25'):
 optional=Counter({c:v for c,v in observed['focused-'+jdk].items() if c[0] not in default_suites[jdk]})
 assert sum(optional.values())==58
 combined[jdk]=default_cases[jdk]+optional
 assert sum(combined[jdk].values())==1047 and len({c[0] for c in combined[jdk]})==115
assert combined['21']==combined['25']
inventory={}
for module in builder.selected_modules(profiles):
 for path in (root/module/'src/test/java').rglob('*.java'):
  if not(path.stem.startswith('Test') or path.stem.endswith(('Test','Tests','TestCase'))):continue
  package=re.search(r'^package\s+([^;]+);',path.read_text(encoding='utf-8'),re.M).group(1)
  inventory[package+'.'+path.stem]=path.relative_to(root).as_posix()
assert set(inventory)=={c[0] for c in combined['21']}
for label,name,hashes in [('negative-21','negative-source.zip',negative),('focused-21','source.zip',inputs)]:
 with zipfile.ZipFile(out/name,'x',zipfile.ZIP_DEFLATED) as z:
  for n,value in hashes.items():
   p=work/label/'source'/n;assert sha(p.read_bytes())==value;z.write(p,n)
for n in ('base.json','parent-source.zip','parent-source-hashes.json','checks.json','check-0.log','check-1.log',
          'dependencies.py','dependencies.json','admission.jsonl','validate.py','run_when_available.py','prepare_archive.py',
          'archive.py','verify.py','preparation-notes.json','compress_owned.py','space-before.json','compression.json','compression-0.log','compression-1.log'):
 shutil.copy2(work/n,out/n)
summary=dict(recordedAt=datetime.now(timezone.utc).isoformat(),baseCommit=base,newTests=14,testsPerJdk=84,suitesPerJdk=9,
 sourceInputs=357,archivedOriginalReports=19,sourceSha256=changes,existingRelevantCasesPreserved=70,
 newTestCases=[list(c) for c in sorted(added)],negativeTestCases=failed_cases,
 selectedSuites=sorted(suites_by_label['focused-21']),testSourceInventory=inventory,
 defaultReportArchives=baseline_paths,optionalBaselineReports=optional_paths,
 combined=dict(testsPerJdk=1047,suitesPerJdk=115,unchangedDefaultInputs=327,defaultTestsPerJdk=989,optionalTestsPerJdk=58,
               sourceEvidence='docs/evidence/p11/default-unit-closure/summary.json',exactCaseIdentitiesMatchAcrossJdks=True),
 limits=[
  'Both Windows JDK21/25 freshly compile eight modules with all three bridge profiles and pass84 selected tests/9 suites. All44 optional prior cases plus14 new and26 related default cases pass. Default327 inputs remain byte-identical to the immediately preceding989-case full verification;combined coverage is1047 cases/115 suites,not a new one-command full verify/package run.',
  'Two focused failures reproduced against exact parent production;negative tests are a two-case addition to original11 Helstera catalog tests. Final has25 catalog tests. Input snapshots preserve both versions.',
  'Helstera API/root/registry identity and lifecycle checked before/after read;model identity reread after metadata copy. Reentrancy blocked with guard cleanup on exceptions/errors. Checks are observations,not an atomic provider lease and cannot detect changes restored between checks or guarantee arbitrary in-place provider object mutation snapshots.',
  'Actual compiled upstream APIs with unit proxies;CraftEngine resource coordinator and Cookery registry/records are actual cached classes. Eight provider JAR/POM bytes match current locks and prior preparation. APIs/upstream tests were not rebuilt/rerun;provider runtime,resource-pack visuals,Folia and human acceptance remain unverified in this batch.',
  'Serial192MiB heap/128MiB metaspace,1000MiB physical+commit,256MiB disk and no otherJava at admission. Resource waits and a Python helper import preparation failure did not launch Java. Two owned historical directories compressed with all3005 persisted prehashes unchanged;no deletion or reclamation amount claimed.',
  'Module boundaries passed. No candidate,server,real assets,operator roots,release,push or phase acceptance. Python/Node production unchanged and their suites not rerun.'
 ])
(out/'summary.json').write_text(json.dumps(summary,indent=2)+'\n')
manifest={p.relative_to(out).as_posix():dict(sha256=sha(p.read_bytes()),bytes=p.stat().st_size) for p in sorted(out.rglob('*')) if p.is_file()}
(out/'manifest.json').write_text(json.dumps(manifest,indent=2)+'\n')
print(json.dumps(dict(files=len(manifest),testsPerJdk=84,newTests=14,combinedTestsPerJdk=1047,sourceInputs=357)))
