from pathlib import Path
import sys,json,re,hashlib,zipfile,xml.etree.ElementTree as E
r=Path(__file__).resolve().parents[2];w=Path(__file__).resolve().parent
sys.path.insert(0,str(r/'scripts'));import build_release_candidate as b
archives=[r/'docs/evidence/p7/draft-command-flows/final-21/reports.zip',r/'docs/evidence/p11/editor-command-flows/java21-final/reports.zip']
cases=[];seen=set()
for archive in archives:
 with zipfile.ZipFile(archive) as z:
  for name in z.namelist():
   s=E.fromstring(z.read(name));cls=s.get('name')
   if cls in seen:continue
   seen.add(cls);assert not any(int(s.get(k,'0')) for k in ('failures','errors','skipped'))
   for c in s.findall('testcase'):
    n=c.get('name');n=n[:-2] if n.endswith('()') else n;cases.append((c.get('classname'),n))
assert len(cases)==len(set(cases))
(w/'baseline.json').write_text(json.dumps(dict(cases=sorted(cases),priorReportArchives={p.relative_to(r).as_posix():hashlib.sha256(p.read_bytes()).hexdigest() for p in archives}),indent=2)+'\n')
new=[];focused=[]
for kind,name in [('blueprint','Blueprint'),('program','Program')]:
 cls=f'dev.stargenesis.paper.{kind}.{name}ControllerTest'
 path=f'stargenesis-paper/src/test/java/dev/stargenesis/paper/{kind}/{name}ControllerTest.java'
 old=set(re.findall(r'@Test\s+void\s+(\w+)\(',(w/'before'/path).read_text(encoding='utf-8')))
 current=set(re.findall(r'@Test\s+void\s+(\w+)\(',(r/path).read_text(encoding='utf-8')))
 assert old<=current
 new.extend((cls,n) for n in current-old);focused.extend((cls,n) for n in current)
assert len(new)==36 and len(focused)==66
inputs=b.build_input_hashes(r,tuple(b.PROFILES))
for label,selected in (('focused',focused),('related',cases+new)):
 v=dict(classes=sorted({x[0] for x in selected}),cases=sorted(selected),sourceHashes=inputs)
 (w/(label+'.json')).write_text(json.dumps(v,indent=2)+'\n')
print(json.dumps(dict(newTests=len(new),previousTests=len(cases),relatedTests=len(cases)+len(new),relatedClasses=len({c[0] for c in cases+new}),inputs=len(inputs))))
