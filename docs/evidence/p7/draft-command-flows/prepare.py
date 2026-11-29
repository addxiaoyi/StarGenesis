from pathlib import Path
import sys,json,re,hashlib,zipfile,xml.etree.ElementTree as E
r=Path(__file__).resolve().parents[2];w=Path(__file__).resolve().parent
sys.path.insert(0,str(r/'scripts'));import build_release_candidate as b
archive=r/'docs/evidence/p8/command-authorization/final-21/reports.zip'
cases=[]
with zipfile.ZipFile(archive) as z:
 for name in z.namelist():
  s=E.fromstring(z.read(name));assert not any(int(s.get(k,'0')) for k in ('failures','errors','skipped'))
  for c in s.findall('testcase'):
   n=c.get('name');n=n[:-2] if n.endswith('()') else n;cases.append((c.get('classname'),n))
assert len(cases)==len(set(cases))==259
(w/'baseline.json').write_text(json.dumps(dict(cases=sorted(cases),priorReportArchives={archive.relative_to(r).as_posix():hashlib.sha256(archive.read_bytes()).hexdigest()}),indent=2)+'\n')
c='dev.stargenesis.paper.arena.ArenaDraftCommandTest';p=r/'stargenesis-paper/src/test/java/dev/stargenesis/paper/arena/ArenaDraftCommandTest.java'
new=[(c,n) for n in re.findall(r'@Test\s+void\s+(\w+)\(',p.read_text(encoding='utf-8'))]
inputs=b.build_input_hashes(r,tuple(b.PROFILES))
for label,selected in (('focused',new),('related',cases+new)):
 v=dict(classes=sorted({x[0] for x in selected}),cases=sorted(selected),sourceHashes=inputs)
 (w/(label+'.json')).write_text(json.dumps(v,indent=2)+'\n')
print(json.dumps(dict(newTests=len(new),previousTests=len(cases),relatedTests=len(cases)+len(new),relatedClasses=len({c[0] for c in cases+new}),inputs=len(inputs))))
