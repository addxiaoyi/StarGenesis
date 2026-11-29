from pathlib import Path
from collections import Counter
import hashlib,json,subprocess,sys,zipfile,xml.etree.ElementTree as E
r=next(p for p in Path(__file__).resolve().parents if (p/'scripts/build_release_candidate.py').is_file())
out=r/'docs/evidence/p1/command-lifecycle';staged='--staged' in sys.argv
read=lambda p:json.loads(p.read_text(encoding='utf-8-sig'))
sha=lambda d:hashlib.sha256(d).hexdigest()
norm=lambda d:d.replace(b'\r\n',b'\n')
manifest=read(out/'manifest.json')
assert {p.relative_to(out).as_posix() for p in out.rglob('*') if p.is_file()}==set(manifest)|{'manifest.json'}
for name,record in manifest.items():
 data=(out/name).read_bytes();assert dict(bytes=len(data),sha256=sha(data))==record,name
 if staged:assert subprocess.check_output(['git','show',':'+(out/name).relative_to(r).as_posix()],cwd=r)==data,name
if staged:assert subprocess.check_output(['git','show',':'+(out/'manifest.json').relative_to(r).as_posix()],cwd=r)==(out/'manifest.json').read_bytes()
summary=read(out/'summary.json');inputs=read(out/'source-hashes.json');base=read(out/'base.json')
assert len(inputs)==summary['sourceInputs']==416
for name,digest in inputs.items():
 data=(r/name).read_bytes();assert sha(data)==digest,name
 if staged:assert norm(subprocess.check_output(['git','show',':'+name],cwd=r))==norm(data),name
production=['stargenesis-paper/src/main/java/dev/stargenesis/paper/lab/LabController.java','stargenesis-paper/src/main/java/dev/stargenesis/paper/lab/LabMenu.java']
new_helper='stargenesis-paper/src/main/java/dev/stargenesis/paper/lab/LabPlayerAccess.java'
test='stargenesis-paper/src/test/java/dev/stargenesis/paper/lab/LabControllerTest.java'
with zipfile.ZipFile(out/'before-source.zip') as z, zipfile.ZipFile(out/'negative-21/source.zip') as n:
 assert {name:sha(z.read(name)) for name in z.namelist()}==base['sourceHashes']
 for name in z.namelist():assert norm(subprocess.check_output(['git','show',base['commit']+':'+name],cwd=r))==norm(z.read(name))
 before=norm(z.read(production[0])).decode('utf-8');negative=norm(n.read(production[0])).decode('utf-8');start='    public boolean isAvailable()'
 assert before[before.index(start):].replace('new LabMenu(session, this)','menuFactory.apply(session, this)').replace('    private void tick() {','    void tick() {')==negative[negative.index(start):]
 before=norm(z.read(production[1])).decode('utf-8');negative=norm(n.read(production[1])).decode('utf-8');start='    void render()';end='    private static boolean visible'
 assert before[before.index(start):before.index(end)]==negative[negative.index(start):negative.index(end)]
for name in production:
 assert 'Bukkit.' not in (r/name).read_text(encoding='utf-8')
assert 'getDeclaredField' not in (r/test).read_text(encoding='utf-8')
for leaf in ['LabExperiment.java','LabPersistence.java','LabEvidenceCapacity.java']:
 name='stargenesis-paper/src/main/java/dev/stargenesis/paper/lab/'+leaf
 assert norm(subprocess.check_output(['git','show',base['commit']+':'+name],cwd=r))==norm((r/name).read_bytes())
baseline=read(out/'baseline.json');previous=Counter(tuple(c) for c in baseline['cases']);assert len(previous)==sum(previous.values())==693
observed=Counter();seen=set()
for name,digest in baseline['priorReportArchives'].items():
 assert sha((r/name).read_bytes())==digest
 with zipfile.ZipFile(r/name) as z:
  for n in z.namelist():
   s=E.fromstring(z.read(n));cls=s.get('name')
   if cls in seen:continue
   seen.add(cls);assert not any(int(s.get(k,'0')) for k in ('failures','errors','skipped'))
   for c in s.findall('testcase'):
    name=c.get('name');name=name[:-2] if name.endswith('()') else name;observed[(c.get('classname'),name)]+=1
assert observed==previous
dep=read(out/'dependency-baseline.json');assert sha((r/dep['evidence']).read_bytes())==dep['sha256'];known=read(r/dep['evidence'])['dependencySha256']
expected={'negative-21':(17,17),'focused-21':(17,0),'expanded-21':(46,0),'final-21':(743,0),'final-25':(743,0)}
cases={};reports=0
for label,(tests,failures) in expected.items():
 folder=out/label;result=read(folder/'result.json');selection=read(folder/'selection.json')
 assert result['passed']==(not failures) and result['exitCode']==(1 if failures else 0)
 assert all(result[k] for k in ('sourceUnchanged','dependenciesUnchanged','exactCaseInventory','exactClassInventory','consistentReports','noJvmDiagnostics'))
 hashes=read(folder/'source-hashes.json')
 with zipfile.ZipFile(folder/'source.zip') as z:
  assert len(z.namelist())==len(set(z.namelist()))==len(hashes)
  assert {n:sha(z.read(n)) for n in z.namelist()}==hashes==selection['sourceHashes']
 with zipfile.ZipFile(folder/'compiled.zip') as z:
  compiled=read(folder/'compiled-hashes.json');assert len(z.namelist())==len(set(z.namelist()))==len(compiled)==result['compiledFiles']
  assert {n:sha(z.read(n)) for n in z.namelist()}==compiled
 if label.startswith('final'):assert hashes==inputs
 elif label=='negative-21':
  assert set(inputs)-set(hashes)=={new_helper} and set(hashes)<=set(inputs)
  assert {name for name in hashes if hashes[name]!=inputs[name]}==set(production+[test])
 else:
  assert set(inputs)==set(hashes)
  assert {name for name in hashes if hashes[name]!=inputs[name]}<=set(production+[new_helper,test])
 dependencies=read(folder/'test-dependencies.json');assert dependencies and all(known.get(p)==h for p,h in dependencies.items())
 totals=dict(tests=0,failures=0,errors=0,skipped=0);actual=Counter();suites=set()
 with zipfile.ZipFile(folder/'reports.zip') as z:
  assert len(z.namelist())==len(set(z.namelist()))==result['reports'];reports+=len(z.namelist())
  for name in z.namelist():
   s=E.fromstring(z.read(name));entries=s.findall('testcase');assert s.get('name') not in suites;suites.add(s.get('name'))
   assert len(entries)==int(s.get('tests'))
   for key in totals:totals[key]+=int(s.get(key,'0'))
   for key,tag in (('failures','failure'),('errors','error'),('skipped','skipped')):
    assert sum(c.find(tag) is not None for c in entries)==int(s.get(key,'0'))
   for c in entries:
    assert c.get('classname')==s.get('name') and c.get('name')
    assert not any(c.find(t) is not None for t in ('error','skipped','flakyFailure','flakyError','rerunFailure','rerunError'))
    n=c.get('name');n=n[:-2] if n.endswith('()') else n;actual[(c.get('classname'),n)]+=1
 assert totals==result['tests']==dict(tests=tests,failures=failures,errors=0,skipped=0)
 assert len(actual)==sum(actual.values())==tests
 assert actual==Counter(tuple(c) for c in result['cases'])==Counter(tuple(c) for c in selection['cases'])
 assert suites==set(selection['classes']);cases[label]=actual
 admission=result['admission'];guard=result['resourceGuard']
 assert admission['ready'] and admission['stableSamples']>=3 and not admission['otherJavaProcesses']
 assert min(admission['physicalMiB'],admission['commitMiB'])>=1000 and admission['diskMiB']>=1024
 assert not guard['aborted'] and min(guard['minimumPhysicalMiB'],guard['minimumCommitMiB'])>=384 and guard['minimumFreeDiskMiB']>=256
assert cases['final-21']==cases['final-25'] and previous<=cases['final-21']
added=cases['final-21']-previous;assert len(added)==summary['newTests']==50
assert cases['negative-21']==cases['focused-21'] and cases['expanded-21']<=added
assert cases['negative-21']<=added and sum(cases['negative-21'].values())==summary['oldProductionFailures']==17
assert len({c[0] for c in cases['final-21']})==50 and reports==summary['originalReports']==103
assert summary['changedSources']=={n:inputs[n] for n in summary['changedSources']}
assert all(c['exitCode']==0 for c in read(out/'checks.json'))
print(json.dumps(dict(passed=True,newTests=50,relatedTestsPerJdk=743,relatedClasses=50,oldProductionFailures=17,originalReports=103,staged=staged)))
