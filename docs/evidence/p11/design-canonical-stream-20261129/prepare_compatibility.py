import copy,hashlib,json,random,re
from pathlib import Path
from run import WORK,ROOT,run
inputs=WORK/'inputs'; cases=json.loads((ROOT/'.work/utf8-budget-20261129/inputs/cases.json').read_text()); rng=random.Random(292026)
def dump(v):return json.dumps(v,ensure_ascii=True,separators=(',',':'))
def canonical(v):
 if isinstance(v,dict):
  result={k:canonical(v[k]) for k in sorted(v)}
  if isinstance(result.get('editors'),list):
   def text(v):
    if isinstance(v,(dict,list)):return ''
    if v is None:return 'null'
    if v is True:return 'true'
    if v is False:return 'false'
    return str(v)
   result['editors']=sorted(text(x) for x in result['editors'])
  return result
 if isinstance(v,list):return [canonical(x) for x in v]
 return v
def sign(root):
 r=canonical(root);r['metadata'].pop('hash',None)
 text=json.dumps(r,ensure_ascii=False,separators=(',',':'))
 text=re.sub(r'\\u00[0-9a-f]{2}',lambda m:m[0][:2]+m[0][2:].upper(),text)
 root['metadata']['hash']=hashlib.sha256(text.encode('utf8',errors='replace')).hexdigest()
def add(name,root,method,accepted):
 file=name+'.json';(inputs/file).write_text(dump(root)+'\n');cases.append(dict(name=name,file=file,method=method,accepted=accepted))
sources=['quote " slash / backslash \\ control '+''.join(chr(i) for i in range(32)),
         'accent é space  CJK 界 supplementary 🚀 separator \u2028 \u2029',
         'ordered source '+''.join(chr(i) for i in range(127,160))]
for kind in ['blueprint','program','protocol','contract','arena_ruleset','arena_ruleset-v2']:
 for i,source in enumerate(sources):
  root=json.loads((inputs/(kind+'.json')).read_text());m=root['metadata'];m['source']=source
  m['permissions']['editors']=[f'00000000-0000-0000-0000-{n:012x}' for n in [15,2,10,3]]
  m['dependencies']=m['dependencies']+[{'id':{'value':f'probe:dep-{n}'},'version':'1.0.0','hash':str(n)*64} for n in [2,1]]
  sign(root);add(f'canonical-{kind}-{i}-load',root,'load',True)
  m['hash']='';add(f'canonical-{kind}-{i}-seal',root,'seal',True)
for i,value in enumerate([None,True,False,0,-123,'text',[],{},[None,False,17,{'editors':[3,1]},[2,1]]]):
 for placement in ['root','metadata','permissions']:
  root=json.loads((inputs/'blueprint.json').read_text());dest=root if placement=='root' else root['metadata'] if placement=='metadata' else root['metadata']['permissions']
  dest['extra']={'hash':'nested hash stays signed','editors':value};sign(root)
  add(f'canonical-malformed-{placement}-{i}',root,'load',False)
for i,name in enumerate(['hash','editors','\ud800','\udc00','quote"slash\\','🚀','\u2028']):
 root=json.loads((inputs/'blueprint.json').read_text());root[name]={'hash':'inner','editors':[3,'2',False,{},None]};sign(root)
 add(f'canonical-unknown-field-{i}',root,'load',False)
(inputs/'cases.json').write_text(json.dumps(cases,indent=2)+'\n')
run('baseline-compatibility-v3',['/usr/lib/jvm/java-21-openjdk-amd64/bin/java','-Xms256m','-Xmx256m','-cp',str(WORK/'baseline.jar')+':'+str(WORK/'probe-classes'),'DesignCodecAllocationProbe','verify',str(inputs),str(WORK/'baseline-results')])
# A fixed baseline wire fixture checks escaping, set order and list order in repository tests.
fixture=WORK/'baseline-results/canonical-blueprint-0-load.json'
target=ROOT/'stargenesis-design/src/test/resources/canonical-blueprint.json';target.write_bytes(fixture.read_bytes())
(WORK/'compatibility-preparation.json').write_text(json.dumps({'cases':len(cases),'accepted':sum(c['accepted'] for c in cases),'rejected':sum(not c['accepted'] for c in cases),'golden_source':'e942200 packaged baseline','golden_sha256':hashlib.sha256(fixture.read_bytes()).hexdigest()},indent=2)+'\n')
print('cases',len(cases))
