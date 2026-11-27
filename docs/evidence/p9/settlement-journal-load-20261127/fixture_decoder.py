"""Recompute raw diagnostic percentiles and independently decode every persisted recovery fixture."""
from pathlib import Path,PurePosixPath
import collections,hashlib,json,math,struct,sys,uuid,zipfile

def sha(data):return hashlib.sha256(data).hexdigest()
class Reader:
 def __init__(self,data):self.data,self.at=data,0
 def take(self,n):
  assert 0<=n<=len(self.data)-self.at
  value=self.data[self.at:self.at+n];self.at+=n;return value
 def num(self,fmt):return struct.unpack(fmt,self.take(struct.calcsize(fmt)))[0]
 def text(self):return self.take(self.num('>H')).decode('utf-8')
 def identity(self):return str(uuid.UUID(bytes=self.take(16)))
 def end(self):assert self.at==len(self.data)
def payload(data,budget):
 assert 64<=len(data)<=budget and sha(data[:-32])==data[-32:].hex()
 return Reader(data[:-32])
def checkpoint(data,maximum=False,final=False):
 r=payload(data,20*1024);assert (r.num('>I'),r.num('>I'))==(0x53475331,2)
 assert r.identity()==str(uuid.UUID(int=202)) and r.identity()==str(uuid.UUID(int=201))
 assert r.text()==('p'*64 if maximum else 'latency-fixture')
 assert r.num('>i')==(16 if maximum else 1)
 for _ in range(16 if maximum else 1):
  assert (r.text(),r.text(),r.text(),r.num('>q'))==(('一'*128,'丁'*128,'丂'*128,1_000_000_000_000) if maximum else ('buyer','seller','ore',12))
 value=(r.num('>B'),r.num('>i'),r.num('>q'),r.text());r.end()
 if final:assert value==(0x40,0,222,'')
 return value
def decision(data,maximum):
 r=payload(data,44*1024);assert r.num('>I')==0x53475231
 identity=r.text();assert str(uuid.UUID(identity))==identity
 assert [r.text() for _ in range(4)]==['CONSOLE','extension.latency','1.0.0','a'*64]
 before=checkpoint(r.take(r.num('>i')),maximum);after=checkpoint(r.take(r.num('>i')),maximum);r.end()
 assert before==((0x40,15,90,'七'*240) if maximum else (0x40,0,2,''))
 assert after==((0x20,16,91,'') if maximum else (0x20,1,3,''))
 if maximum:assert len(data)==38529
 return identity

def review(directory):
 root=Path(directory);manifest=json.loads((root/'manifest.json').read_text())
 assert manifest['plugin_sha256']=='35b7d40222afbdc1b651bbd97e84dcaac0f5e1c00e077282b0a55364a5402512'
 for name,digest in manifest['files'].items():assert sha((root/name).read_bytes())==digest
 inputs=json.loads((root/'inputs.json').read_text());assert inputs['plugin_sha256']==manifest['plugin_sha256']
 assert inputs['fixture_sha256']==sha((root/'StorageLatencyProbe-initial.java').read_bytes())
 stats={};samples=warmups=0
 for batch,count in [('current-01',13),('maximum-01',2)]:
  assert not (root/(batch+'.stderr')).read_bytes()
  rows=[json.loads(line) for line in (root/(batch+'.jsonl')).read_text().splitlines()]
  assert len(rows)==count+1 and rows[-1]['complete'] and rows[-1]['operations']==count
  for row in rows[:-1]:
   name=row['operation'];raw=row['nanoseconds'];warmup=row['warmup'];assert name not in stats
   assert all(type(n) is int and n>0 for n in raw) and 0<warmup<len(raw)
   if 'maximum' in name:assert warmup==3 and len(raw)==15
   elif name=='audit-page-of-4096':assert warmup==5 and len(raw)==35
   elif name.startswith('audit-page'):assert warmup==5 and len(raw)==105
   else:assert warmup==20 and len(raw)==220
   values=sorted(raw[warmup:]);samples+=len(values);warmups+=warmup
   stats[name]={'measured_samples':len(values),'warmup_samples':warmup,
    'p50_ms':values[math.ceil(len(values)*.5)-1]/1e6,'p95_ms':values[math.ceil(len(values)*.95)-1]/1e6,
    'max_ms':values[-1]/1e6}
 counts=collections.Counter();members=0
 with zipfile.ZipFile(root/'persisted-fixtures.zip') as archive:
  seen=set()
  for info in archive.infolist():
   name=PurePosixPath(info.filename);assert not name.is_absolute() and '..' not in name.parts
   assert info.filename not in seen and not info.is_dir() and 0<info.file_size<100_000
   seen.add(info.filename);data=archive.read(info);members+=1
   if name.suffix=='.review':
    maximum=name.parts[0]=='maximum-01';identity=decision(data,maximum)
    assert name.name==identity+'.review';counts['/'.join(name.parts[:2])]+=1
   elif name.suffix=='.saga':checkpoint(data,False,True);counts['final-sagas']+=1
 assert counts=={'current-01/audit-write':220,'current-01/audit-read-1':1,'current-01/audit-read-256':256,
  'current-01/audit-read-4096':4096,'maximum-01/audit-read-256':256,'maximum-01/audit-read-4096':4096,'final-sagas':1}
 return {'passed':True,'statistics':stats,'percentile_method':'Nearest rank over measured samples; warmups retained separately, no samples discarded.',
  'measured_samples':samples,'warmup_samples':warmups,'fixture_members':members,'decoded':dict(counts),
  'scope':manifest['scope']}
if __name__=='__main__':print(json.dumps(review(sys.argv[1]),ensure_ascii=False,indent=2))
