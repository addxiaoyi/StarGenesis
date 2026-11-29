from pathlib import Path
from collections import Counter
import hashlib,json,subprocess,sys,zipfile,xml.etree.ElementTree as E
r=next(p for p in Path(__file__).resolve().parents if (p/'scripts/build_release_candidate.py').is_file())
out=r/'docs/evidence/p11/plugin-bootstrap';staged='--staged' in sys.argv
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
assert len(inputs)==summary['sourceInputs']==427
for name,digest in inputs.items():
 data=(r/name).read_bytes();assert sha(data)==digest,name
 if staged:assert norm(subprocess.check_output(['git','show',':'+name],cwd=r))==norm(data),name
with zipfile.ZipFile(out/'before-source.zip') as z:
 assert {name:sha(z.read(name)) for name in z.namelist()}==base['sourceHashes']
 for name in z.namelist():assert norm(subprocess.check_output(['git','show',base['commit']+':'+name],cwd=r))==norm(z.read(name))
old_inputs=read(r/'docs/evidence/p11/plugin-entrypoint/source-hashes.json')
baseline=read(out/'baseline.json');assert sha((r/baseline['evidence']).read_bytes())==baseline['sha256']
assert baseline['cases']==read(r/baseline['evidence'])['cases']
previous=Counter(tuple(c) for c in baseline['cases']);new=Counter(tuple(c) for c in baseline['newCases'])
assert len(previous)==sum(previous.values())==701 and len(new)==sum(new.values())==40 and not new&previous
dep=read(out/'dependency-baseline.json');assert sha((r/dep['evidence']).read_bytes())==dep['sha256']
known=read(r/dep['evidence'])['dependencySha256']
expected={'initial-21':(4,0,4),'negative-21':(4,3,0),'negative-expanded-21':(7,5,0),
          'fixed-21':(7,0,0),'expanded-21':(40,0,0),'final-21':(741,0,0),'final-25':(741,0,0)}
cases={};reports=0
service='stargenesis-paper/src/test/resources/META-INF/services/org.bukkit.plugin.PluginLoader'
new_test='stargenesis-paper/src/test/java/dev/stargenesis/paper/StarGenesisPluginLifecycleTest.java'
for label,(tests,failures,errors) in expected.items():
 folder=out/label;result=read(folder/'result.json');selection=read(folder/'selection.json')
 assert result['passed']==(not failures and not errors) and result['exitCode']==(0 if result['passed'] else 1)
 assert all(result[k] for k in ('sourceUnchanged','dependenciesUnchanged','consistentReports','noJvmDiagnostics','exactCaseInventory','exactClassInventory'))
 hashes=read(folder/'source-hashes.json')
 with zipfile.ZipFile(folder/'source.zip') as z:
  assert len(z.namelist())==len(set(z.namelist()))==len(hashes)
  assert {n:sha(z.read(n)) for n in z.namelist()}==hashes==selection['sourceHashes']
  if label in ('initial-21','negative-21','negative-expanded-21'):
   assert all(hashes[n]==h for n,h in old_inputs.items()),'Existing inputs changed before negative run'
   assert set(hashes)-set(old_inputs)==({new_test} if label=='initial-21' else {new_test,service})
 with zipfile.ZipFile(folder/'compiled.zip') as z:
  compiled=read(folder/'compiled-hashes.json')
  assert len(z.namelist())==len(set(z.namelist()))==len(compiled)==result['compiledFiles']
  assert {n:sha(z.read(n)) for n in z.namelist()}==compiled
  assert 'stargenesis-paper/target/classes/META-INF/services/org.bukkit.plugin.PluginLoader' not in compiled
  if label!='initial-21':
   assert z.read('stargenesis-paper/target/test-classes/META-INF/services/org.bukkit.plugin.PluginLoader')==(r/service).read_bytes()
 if label.startswith('final'):assert hashes==inputs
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
    assert not any(c.find(t) is not None for t in ('skipped','flakyFailure','flakyError','rerunFailure','rerunError'))
    if label=='initial-21':assert 'DummyPluginLoaderImplHolder' in c.find('error').text
    else:assert c.find('error') is None
    n=c.get('name');n=n[:-2] if n.endswith('()') else n;actual[(c.get('classname'),n)]+=1
 assert totals==result['tests']==dict(tests=tests,failures=failures,errors=errors,skipped=0)
 assert len(actual)==sum(actual.values())==tests
 assert actual==Counter(tuple(c) for c in result['cases'])==Counter(tuple(c) for c in selection['cases'])
 assert suites==set(selection['classes']);cases[label]=actual
 admission=result['admission'];guard=result['resourceGuard']
 assert admission['ready'] and admission['stableSamples']>=3 and not admission['otherJavaProcesses']
 assert min(admission['physicalMiB'],admission['commitMiB'])>=1000 and admission['diskMiB']>=1024
 assert not guard['aborted'] and min(guard['minimumPhysicalMiB'],guard['minimumCommitMiB'])>=384 and guard['minimumFreeDiskMiB']>=256
assert cases['final-21']==cases['final-25']==previous+new
assert len({c[0] for c in cases['final-21']})==summary['relatedClassesPerJdk']==37
assert cases['initial-21']==cases['negative-21'] and cases['negative-21']<=cases['negative-expanded-21']==cases['fixed-21']
assert cases['fixed-21']<=cases['expanded-21']==new
assert reports==summary['originalReports']==80
assert summary['changedSources']=={n:inputs[n] for n in summary['changedSources']}
assert set(inputs)-set(old_inputs)=={new_test,service,'stargenesis-paper/src/test/java/dev/stargenesis/paper/GenesisConfigurationTest.java',
                                  'stargenesis-paper/src/main/java/dev/stargenesis/paper/GenesisConfiguration.java'}
assert {n for n in old_inputs if old_inputs[n]!=inputs[n]}=={'stargenesis-paper/src/main/java/dev/stargenesis/paper/StarGenesisPlugin.java'}
assert all(c['exitCode']==0 for c in read(out/'checks.json'))
assert not summary['fullMatrixRerun'] and not summary['push'] and summary['acceptance']=='deferred'
print(json.dumps(dict(passed=True,newTests=40,relatedTestsPerJdk=741,relatedClasses=37,oldProductionFailures=5,originalReports=80,staged=staged)))
