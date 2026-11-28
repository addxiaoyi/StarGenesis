from collections import Counter
from pathlib import Path
import hashlib,json,re,subprocess,sys,zipfile
import xml.etree.ElementTree as ET

root=Path(__file__).resolve().parents[2];out=root/'docs/evidence/p10/model-catalog-lifecycle'
def read(p):return json.loads(p.read_text(encoding='utf-8-sig'))
def sha(data):return hashlib.sha256(data).hexdigest()
def cases(s):return Counter((c.get('classname'),c.get('name')) for c in s.findall('testcase'))
summary=read(out/'summary.json');manifest=read(out/'manifest.json')
assert {p.relative_to(out).as_posix() for p in out.rglob('*') if p.is_file()}==set(manifest)|{'manifest.json'}
for name,value in manifest.items():
 data=(out/name).read_bytes();assert sha(data)==value['sha256'] and len(data)==value['bytes']
 if '--staged' in sys.argv:assert subprocess.check_output(['git','show',':'+(out/name).relative_to(root).as_posix()],cwd=root)==data
if '--staged' in sys.argv:assert subprocess.check_output(['git','show',':'+(out/'manifest.json').relative_to(root).as_posix()],cwd=root)==(out/'manifest.json').read_bytes()
inputs=read(out/'focused-21/source-hashes.json');negative=read(out/'negative-21/source-hashes.json');parent=read(out/'parent-source-hashes.json')
assert len(inputs)==len(negative)==len(parent)==357
for name,hashes in [('source.zip',inputs),('negative-source.zip',negative),('parent-source.zip',parent)]:
 with zipfile.ZipFile(out/name) as z:
  assert len(z.namelist())==len(set(z.namelist()))==357
  assert {n:sha(z.read(n)) for n in z.namelist()}==hashes
assert all(sha((root/n).read_bytes())==v for n,v in inputs.items())
assert summary['sourceSha256']=={n:v for n,v in inputs.items() if negative[n]!=v} and len(summary['sourceSha256'])==2
with zipfile.ZipFile(out/'parent-source.zip') as old,zipfile.ZipFile(out/'negative-source.zip') as neg:
 for n in parent:
  data=old.read(n).replace(b'\r\n',b'\n')
  assert subprocess.check_output(['git','show',summary['baseCommit']+':'+n],cwd=root).replace(b'\r\n',b'\n')==data
  if n!='stargenesis-helstera/src/test/java/dev/stargenesis/helstera/HelsteraModelCatalogTest.java':assert neg.read(n).replace(b'\r\n',b'\n')==data
deps=read(out/'dependencies.json')
for field in ('artifacts','locks','historicalPreparationEvidence'):
 for name,value in deps[field].items():assert sha((root/name).read_bytes())==value
observed={};suites={};raw=0
for label in ('negative-21','focused-21','focused-25'):
 folder=out/label;r=read(folder/'result.json')
 assert r['sourceUnchanged'] and r['dependenciesUnchanged'] and read(folder/'dependencies.json')==deps
 assert read(folder/'source-hashes.json')==(negative if label=='negative-21' else inputs)
 seen=Counter();names=set();totals=dict(tests=0,failures=0,errors=0,skipped=0);failed=Counter();found=set()
 with zipfile.ZipFile(folder/'reports.zip') as z:
  assert len(z.namelist())==len(set(z.namelist()))==r['reports'];raw+=len(z.namelist())
  for n in z.namelist():
   s=ET.fromstring(z.read(n));assert s.get('name') not in names;names.add(s.get('name'));seen.update(cases(s))
   for k in totals:totals[k]+=int(s.get(k,'0'))
   failed.update((c.get('classname'),c.get('name')) for c in s.findall('testcase') if c.find('failure') is not None)
   props={p.get('name'):p.get('value') for p in s.find('properties')}
   found.update(n for n in props['surefire.test.class.path'].split(';') if n in deps['artifacts'] and n.endswith('.jar'))
 assert totals==r['tests']
 if label=='negative-21':
  assert not r['passed'] and r['exitCode']!=0 and totals==dict(tests=2,failures=2,errors=0,skipped=0)
  assert failed==seen==Counter(tuple(c) for c in summary['negativeTestCases']) and r['reports']==1
 else:
  assert r['passed'] and r['exitCode']==0 and totals==dict(tests=84,failures=0,errors=0,skipped=0) and r['reports']==9
  assert len(found)==4 and names==set(summary['selectedSuites'])
 observed[label]=seen;suites[label]=names
assert raw==summary['archivedOriginalReports']==19 and observed['focused-21']==observed['focused-25']
defaults={'21':Counter(),'25':Counter()}
for name,value in summary['defaultReportArchives'].items():
 p=root/name;assert sha(p.read_bytes())==value
 jdk='25' if '25' in p.parent.name else '21'
 with zipfile.ZipFile(p) as z:
  for n in z.namelist():defaults[jdk].update(cases(ET.fromstring(z.read(n))))
assert defaults['21']==defaults['25'] and sum(defaults['21'].values())==989
default_inputs=read(root/'docs/evidence/p11/default-unit-closure/runtime-21.json')['sourceInputs']
assert len(default_inputs)==327 and all(inputs[n]==v for n,v in default_inputs.items())
old=Counter({c:v for c,v in defaults['21'].items() if c[0] in suites['focused-21']})
optional=Counter()
for name,value in summary['optionalBaselineReports'].items():
 p=root/name;assert sha(p.read_bytes())==value;optional.update(cases(ET.parse(p).getroot()))
assert sum(optional.values())==44;old.update(optional)
assert sum(old.values())==70 and old<=observed['focused-21']
added=observed['focused-21']-old
assert sum(added.values())==14 and added==Counter(tuple(c) for c in summary['newTestCases'])
combined={}
for jdk in ('21','25'):
 default_classes={c[0] for c in defaults[jdk]}
 new_optional=Counter({c:v for c,v in observed['focused-'+jdk].items() if c[0] not in default_classes})
 assert sum(new_optional.values())==58
 combined[jdk]=defaults[jdk]+new_optional
 assert sum(combined[jdk].values())==1047 and len({c[0] for c in combined[jdk]})==115
assert combined['21']==combined['25']
inventory={}
for name in inputs:
 p=Path(name)
 if '/src/test/java/' not in name or p.suffix!='.java':continue
 if not(p.stem.startswith('Test') or p.stem.endswith(('Test','Tests','TestCase'))):continue
 package=re.search(r'^package\s+([^;]+);',(root/name).read_text(encoding='utf-8'),re.M).group(1)
 inventory[package+'.'+p.stem]=name
assert inventory==summary['testSourceInventory'] and set(inventory)=={c[0] for c in combined['21']}
compression=read(out/'compression.json');before=read(out/'space-before.json')
assert compression['verifiedUnchanged'] and compression['files']==len(before)==3005
assert all(row['exitCode']==0 for row in compression['calls']) and not compression['changed'] and not compression['added']
assert all(c['exitCode']==0 for c in read(out/'checks.json')['checks'])
if '--staged' in sys.argv:
 for name in summary['sourceSha256']:
  assert subprocess.check_output(['git','show',':'+name],cwd=root).replace(b'\r\n',b'\n')==(root/name).read_bytes().replace(b'\r\n',b'\n')
print(json.dumps(dict(passed=True,files=len(manifest),testsPerJdk=84,newTests=14,combinedTestsPerJdk=1047,combinedSuites=115,sourceInputs=357)))
