from pathlib import Path
import sys,json,re,hashlib,zipfile,xml.etree.ElementTree as E
r=Path(__file__).resolve().parents[2];w=Path(__file__).resolve().parent
sys.path.insert(0,str(r/'scripts'));import build_release_candidate as b
sources=[r/'docs/evidence/p6/command-authorization/final-21/reports.zip']+list(sorted((r/'docs/evidence/p11/unit-refresh-20261129').glob('java21-*/reports.zip')))
classes=['dev.stargenesis.paper.arena.'+p.stem for p in (r/'stargenesis-paper/src/test/java/dev/stargenesis/paper/arena').glob('*Test.java') if p.stem!='ArenaCommandAuthorizationTest']
classes+=['dev.stargenesis.sim.ArenaMatchWorldTest','dev.stargenesis.sim.ArenaMatchIdentityTest',
 'dev.stargenesis.design.ArenaRulesetWorkspaceTest','dev.stargenesis.paper.runtime.PersistentWorkerTest',
 'dev.stargenesis.paper.runtime.PlayerCommandQueueTest','dev.stargenesis.paper.ecology.EcologyCommandAuthorizationTest',
 'dev.stargenesis.paper.communication.RadioCommandAuthorizationTest','dev.stargenesis.paper.factory.FactoryCommandAuthorizationTest']
cases=[];archives={};seen=set()
for path in sources:
 with zipfile.ZipFile(path) as z:
  used=False
  for name in z.namelist():
   if not name.endswith('.xml'):continue
   s=E.fromstring(z.read(name));cls=s.get('name')
   if cls not in classes or cls in seen:continue
   seen.add(cls);used=True
   assert not any(int(s.get(k,'0')) for k in ('failures','errors','skipped'))
   for c in s.findall('testcase'):
    n=c.get('name');n=n[:-2] if n.endswith('()') else n;cases.append((c.get('classname'),n))
  if used:archives[path.relative_to(r).as_posix()]=hashlib.sha256(path.read_bytes()).hexdigest()
assert set(classes)==seen and len(cases)==len(set(cases))
(w/'baseline.json').write_text(json.dumps(dict(cases=sorted(cases),priorReportArchives=archives),indent=2)+'\n')
c='dev.stargenesis.paper.arena.ArenaCommandAuthorizationTest';p=r/'stargenesis-paper/src/test/java/dev/stargenesis/paper/arena/ArenaCommandAuthorizationTest.java'
new=[(c,n) for n in re.findall(r'@Test\s+void\s+(\w+)\(',p.read_text(encoding='utf-8'))]
inputs=b.build_input_hashes(r,tuple(b.PROFILES))
for label,selected in (('focused',new),('related',cases+new)):
 v=dict(classes=sorted({x[0] for x in selected}),cases=sorted(selected),sourceHashes=inputs)
 (w/(label+'.json')).write_text(json.dumps(v,indent=2)+'\n')
print(json.dumps(dict(newTests=len(new),previousTests=len(cases),relatedTests=len(cases)+len(new),relatedClasses=len(classes)+1,inputs=len(inputs))))
