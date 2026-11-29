from pathlib import Path
import sys,json,re,hashlib,zipfile,xml.etree.ElementTree as E
r=Path(__file__).resolve().parents[2];w=Path(__file__).resolve().parent
sys.path.insert(0,str(r/'scripts'));import build_release_candidate as b
prior=r/'docs/evidence/p11/unit-refresh-20261129'
classes=['dev.stargenesis.paper.ecology.'+n for n in ('EcologyServiceTest','EcologyPersistenceTest','EcologyWorkerLifecycleTest')]
classes += ['dev.stargenesis.paper.runtime.'+n for n in ('PersistentWorkerTest','PlayerCommandQueueTest')]
classes += ['dev.stargenesis.sim.'+n for n in ('EcologyWorldTest','EcologyLongRunTest','EcologyLifecycleV2Test','EcologyDynamicLifecycleV2Test')]
classes += ['dev.stargenesis.paper.communication.'+p.stem for p in (r/'stargenesis-paper/src/test/java/dev/stargenesis/paper/communication').glob('*Test.java')]
cases=[];archives={}
sources=list(sorted(prior.glob('java21-*/reports.zip')))+[r/'docs/evidence/p6/storage-admission/final-21/reports.zip']
for path in sources:
 with zipfile.ZipFile(path) as z:
  used=False
  for name in z.namelist():
   if not name.endswith('.xml'):continue
   s=E.fromstring(z.read(name))
   if s.get('name') not in classes:continue
   used=True
   assert not any(int(s.get(k,'0')) for k in ('failures','errors','skipped'))
   for c in s.findall('testcase'):
    n=c.get('name');n=n[:-2] if n.endswith('()') else n;cases.append((c.get('classname'),n))
  if used:archives[path.relative_to(r).as_posix()]=hashlib.sha256(path.read_bytes()).hexdigest()
assert set(classes)=={c[0] for c in cases},sorted(set(classes)-{c[0] for c in cases})
assert len(cases)==len(set(cases))
(w/'baseline.json').write_text(json.dumps(dict(cases=sorted(cases),priorReportArchives=archives),indent=2)+'\n')
c='dev.stargenesis.paper.ecology.EcologyCommandAuthorizationTest';p=r/'stargenesis-paper/src/test/java/dev/stargenesis/paper/ecology/EcologyCommandAuthorizationTest.java'
new=[(c,n) for n in re.findall(r'@Test\s+void\s+(\w+)\(',p.read_text(encoding='utf-8'))]
inputs=b.build_input_hashes(r,tuple(b.PROFILES))
for label,selected in (('focused',new+[x for x in cases if x[0].endswith('RadioCommandAuthorizationTest')]),('related',cases+new)):
 v=dict(classes=sorted({x[0] for x in selected}),cases=sorted(selected),sourceHashes=inputs)
 (w/(label+'.json')).write_text(json.dumps(v,indent=2)+'\n')
print(json.dumps(dict(newTests=len(new),previousTests=len(cases),relatedTests=len(cases)+len(new),relatedClasses=len(classes)+1,inputs=len(inputs))))
