import json,random,re
from run import WORK
cases=[]
def add(kind,value):
 valid=False
 if value is not None:
  if kind=='id':valid=bool(re.fullmatch(r'[a-z][a-z0-9_-]{0,31}:[a-z0-9][a-z0-9_./-]{0,94}',value)) and len(value)<=128 and '..' not in value and not value.endswith('/')
  else:valid=bool(re.fullmatch(r'[a-z][a-z0-9_:-]{0,63}',value))
 cases.append(dict(name=f'{kind}-{len(cases):05d}',validator=kind,value=value,accepted=valid))
for code in list(range(128))+[0x85,0xa0,0xe9,0x754c,0xd800,0xdbff,0xdc00,0xdfff,0xff10,0xffff]:
 c=chr(code)
 for value in [c+':b','a'+c+':b','a:'+c,'a:b'+c+'z','a:b.'+c+'z','a:b'+c]:add('id',value)
 for value in [c,'a'+c,'a'*63+c]:add('token',value)
for n in [0,1,2,31,32,33,95,128]:
 for p in [0,1,2,94,95,96,128]:add('id','a'*n+':'+'b'*p)
for length in range(67):add('token','a'*length)
for value in [None,'',':','a:b//c','a:b./c','a:b..c','a:b/../c','a:\U0001f680','a:b\ud800\udc00']:
 add('id',value);add('token',value)
randomizer=random.Random(20261129)
for sample in range(500):
 value=''.join(randomizer.choice('abcxyz019_-./:AZ \n\x00界\ud800\udfff') for _ in range(randomizer.randrange(140)))
 add('id',value);add('token',value)
(WORK/'model-cases.json').write_text(json.dumps(cases,ensure_ascii=True,indent=2)+'\n')
print(json.dumps(dict(cases=len(cases),accepted=sum(c['accepted'] for c in cases))))
