"""Independent wire/hash and packaged differential-result review; no Java execution."""
import hashlib,json
from pathlib import Path
sha=lambda raw:hashlib.sha256(raw).hexdigest()
def quote(value):
 escapes={'"':'\\"','\\':'\\\\','\b':'\\b','\f':'\\f','\n':'\\n','\r':'\\r','\t':'\\t'}
 return '"'+''.join(escapes.get(c,'\\u%04X'%ord(c) if ord(c)<32 else c) for c in value)+'"'
def canonical(value):
 if isinstance(value,dict):
  items=[]
  for name in sorted(value,key=lambda s:s.encode('utf-16-be',errors='surrogatepass')):
   v=value[name]
   if name=='editors' and isinstance(v,list):v=sorted(v)
   items.append(quote(name)+':'+canonical(v))
  return '{'+','.join(items)+'}'
 if isinstance(value,list):return '['+','.join(canonical(x) for x in value)+']'
 if isinstance(value,str):return quote(value)
 if value is None:return 'null'
 if value is True:return 'true'
 if value is False:return 'false'
 if isinstance(value,int):return str(value)
 raise AssertionError(('Unsupported accepted wire scalar',value))
def audit(base):
 base=Path(base);cases=json.loads((base/'inputs/cases.json').read_text());expected=json.loads((base/'baseline-documents/results.json').read_text())
 assert len(cases)==len(expected)==212 and len({c['name'] for c in cases})==212
 assert sum(c['accepted'] for c in cases)==81
 assert expected==json.loads((base/'java21-documents/results.json').read_text())==json.loads((base/'java25-documents/results.json').read_text())
 accepted={c['name'] for c in cases if c['accepted']};wire={}
 for label in ['baseline','java21','java25']:
  folder=base/(label+'-documents');assert {p.stem for p in folder.glob('*.json')}==accepted|{'results'}
  for case in cases:
   row=expected[case['name']];assert row['accepted']==case['accepted']
   if not row['accepted']:
    assert row['exception'] in ['dev.stargenesis.design.DesignValidationException','java.lang.SecurityException'];continue
   raw=(folder/(case['name']+'.json')).read_bytes();assert sha(raw)==row['sha256']
   root=json.loads(raw);assert canonical(root).encode('utf8')==raw
   digest=root['metadata'].pop('hash');assert sha(canonical(root).encode('utf8'))==digest
   if label=='baseline':wire[case['name']]=raw
   else:assert wire[case['name']]==raw
 for kind in ['blueprint','program','protocol','contract','arena_ruleset','arena_ruleset-v2']:
  for i in range(3):assert wire[f'canonical-{kind}-{i}-load']==wire[f'canonical-{kind}-{i}-seal']
 for case in cases:
  if case['name'].startswith('canonical-') and not case['accepted']:assert expected[case['name']]['message']=='Invalid BLUEPRINT document'
 return dict(cases=212,accepted=81,rejected=131,artifacts=3,accepted_wire_outputs=243,exact_bytes_and_errors_equal=True,independent_hashes=True)
if __name__=='__main__':
 import sys
 print(json.dumps(audit(sys.argv[1]),indent=2))
