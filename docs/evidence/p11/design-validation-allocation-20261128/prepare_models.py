import hashlib,json,random,string
from pathlib import Path
from run import WORK
rng=random.Random(20261128)
LOWER=set(string.ascii_lowercase);DIGIT=set(string.digits);HEX=DIGIT|set('abcdef')
def valid(kind,value):
 if value is None:return False
 if kind=='id':
  if len(value)>128 or value.count(':')!=1:return False
  ns,path=value.split(':')
  return (1<=len(ns)<=32 and ns[0] in LOWER and set(ns)<=LOWER|DIGIT|set('_-') and
          1<=len(path)<=95 and path[0] in LOWER|DIGIT and set(path)<=LOWER|DIGIT|set('_./-') and '..' not in value and not value.endswith('/'))
 if kind=='token':return 1<=len(value)<=64 and value[0] in LOWER and set(value)<=LOWER|DIGIT|set('_:-')
 if kind=='version':
  parts=value.split('.')
  return len(parts)==3 and all(1<=len(p)<=6 and set(p)<=DIGIT and (p=='0' or p[0]!='0') for p in parts)
 return (kind=='metadata-hash' and value=='') or len(value)==64 and set(value)<=HEX
common=[None,'',' ', '\n', '\r', '\t','界','١','０','\ud800','\udc00']
values={'id':common+['a:b','a_b-c:d/e.f_g-h','a:b//c','a:../b','a:b/','a:b:c','A:b','a:B'],
        'token':common+['a','a0_-:z','a:b','a.b','a/b','A','0a','_a'],
        'version':common+['0.0.0','1.2.3','999999.999999.999999','01.0.0','1.00.0','1.0.00','1000000.0.0','1.0.0-alpha','1.2','1.2.3.4','-1.0.0','١.0.0'],
        'metadata-hash':common+['0123456789abcdef'*4,'0123456789ABCDEF'*4],
        'dependency-hash':common+['0123456789abcdef'*4,'0123456789ABCDEF'*4]}
for n in [0,1,31,32,33,63,64,65,94,95,96,127,128,129,10000]:
 values['id']+=['a'*n+':b','a:'+'b'*n]
 values['token'].append('n'*n)
 for k in ['metadata-hash','dependency-hash']:values[k].append('a'*n)
 for pos in range(3):
  parts=['1','2','3'];parts[pos]='1'*n;values['version'].append('.'.join(parts))
for kind in values:
 for _ in range(250):
  if kind=='id':value=rng.choice(string.ascii_lowercase)+''.join(rng.choices(string.ascii_lowercase+string.digits+'_-',k=rng.randrange(32)))+':'+rng.choice(string.ascii_lowercase+string.digits)+''.join(rng.choices(string.ascii_lowercase+string.digits+'_/.-',k=rng.randrange(95)))
  elif kind=='token':value=rng.choice(string.ascii_lowercase)+''.join(rng.choices(string.ascii_lowercase+string.digits+'_:-',k=rng.randrange(64)))
  elif kind=='version':value='.'.join(str(rng.randrange(1000000)) for _ in range(3))
  else:value=''.join(rng.choices('0123456789abcdef',k=64))
  values[kind].append(value)
  index=rng.randrange(len(value)+1);values[kind].append(value[:index]+rng.choice(['界','\n',' ','\x00','A','/','.','0','\ud800'])+value[index:])
 cases=[]
 for kind,group in values.items():
  for i,value in enumerate(group):cases.append({'name':kind+'-'+str(i),'validator':kind,'value':value,'accepted':bool(valid(kind,value))})
path=WORK/'model-cases.json'
with path.open('x') as output:json.dump(cases,output,ensure_ascii=True,indent=2);output.write('\n')
info={'cases':len(cases),'accepted':sum(c['accepted'] for c in cases),'rejected':sum(not c['accepted'] for c in cases),'sha256':hashlib.sha256(path.read_bytes()).hexdigest(),'seed':20261128,'oracle':'Explicit ASCII character sets, length bounds, component splitting and path restrictions; no regular expressions.'}
with (WORK/'model-cases-summary.json').open('x') as output:json.dump(info,output,indent=2);output.write('\n')
print(json.dumps(info))
