"""Independent canonical JSON hashes and program-editor checkpoint boundaries; no Java decoder."""
from pathlib import Path
import copy,hashlib,json,struct,uuid,sys
LIMIT=262144
OWNER='00000000-0000-0000-0000-000000000001'
COUNTS={'editor_records':0,'design_documents':0,'expected_oversized_documents':0}
def sha(raw):return hashlib.sha256(raw).hexdigest()
def document(raw,allow_oversize=False):
 if isinstance(raw,str):raw=raw.encode()
 assert len(raw)<=LIMIT or allow_oversize
 if len(raw)>LIMIT:COUNTS['expected_oversized_documents']+=1
 doc=json.loads(raw);assert doc['kind']=='PROGRAM' and 1<=len(doc['nodes'])<=256
 canonical=lambda obj:json.dumps(obj,ensure_ascii=False,sort_keys=True,separators=(',',':')).encode()
 assert canonical(doc)==raw
 unsigned=copy.deepcopy(doc);expected=unsigned['metadata'].pop('hash');assert sha(canonical(unsigned))==expected
 assert doc['metadata']['author']==OWNER
 nodes={n['id']:n for n in doc['nodes']};assert len(nodes)==len(doc['nodes'])
 incoming={n:[] for n in nodes}
 for edge in doc['edges']:assert edge['from'] in nodes and edge['to'] in nodes;incoming[edge['to']].append(edge['from'])
 for node in nodes.values():
  params=node['parameters'];assert all(isinstance(v,str) and len(v)<=128 for v in params.values())
  if node['operation']=='CONSTANT':
   assert node['inputType']=='NONE' and not incoming[node['id']] and set(params)=={'value'}
   if node['outputType']=='BOOLEAN':assert params['value'] in ['true','false']
   else:assert node['outputType']=='INTEGER' and -(1<<63)<=int(params['value'])<(1<<63)
  else:
   assert node['operation']=='VECTOR_SELECT' and node['inputType']=='BOOLEAN' and node['outputType']=='VECTOR'
   assert len(incoming[node['id']])==1 and nodes[incoming[node['id']][0]]['outputType']=='BOOLEAN'
   assert set(params)=={'true_dx','true_dy','false_dx','false_dy'}
   for branch in ['true','false']:assert abs(int(params[branch+'_dx']))+abs(int(params[branch+'_dy']))==1
 COUNTS['design_documents']+=1
 return doc

def editor(raw,allow_oversize=False):
 assert len(raw)<=1048576
 offset=0
 def take(n):
  nonlocal offset
  assert 0<=n<=len(raw)-offset
  value=raw[offset:offset+n];offset+=n;return value
 def integer():return struct.unpack('>i',take(4))[0]
 def text():return take(integer())
 assert (integer(),integer(),str(uuid.UUID(bytes=take(16))))==(0x53475031,1,OWNER)
 count,choice=integer(),integer();assert 0<=count<=32 and 0<=choice<24
 saved_raw,draft_raw=text(),text();saved,draft=document(saved_raw,allow_oversize),document(draft_raw,allow_oversize)
 preview=text() if take(1)==b'\x01' else None
 if preview:assert preview==draft_raw;document(preview,allow_oversize)
 history=[document(text(),allow_oversize) for _ in range(count)];assert offset==len(raw)
 for doc in [draft,*history]:
  expected=copy.deepcopy(saved['metadata']);expected.pop('hash');actual=copy.deepcopy(doc['metadata']);actual.pop('hash');assert actual==expected
 COUNTS['editor_records']+=1
 return {'saved':saved,'draft':draft,'preview':preview is not None,'history':history,'choice':choice}

def verify(root):
 root=Path(root)
 for key in COUNTS:COUNTS[key]=0
 for name,length in [('near-limit',LIMIT-1),('at-limit',LIMIT)]:
  raw=(root/'fixtures'/(name+'.json')).read_bytes();assert len(raw)==length;document(raw)
 for count in [64,256]:
  data=editor((root/'fixtures'/f'history-{count}.editor').read_bytes());assert len(data['draft']['nodes'])==count and data['history']
 for artifact in ['old21','new21','old25','new25']:
  base=root/'parity'/artifact; fixed=artifact.startswith('new')
  findings=json.loads((base/'boundaries.json').read_text())
  for excess in [1,32,64]:
   unsigned=(root/'fixtures'/f'overflow-{excess}.json').read_bytes();assert len(unsigned)==LIMIT+excess-64
   assert json.loads(unsigned)['metadata']['hash']==''
   assert findings[f'seal_{excess}']['rejected']==fixed
   if not fixed:
    raw=(base/f'overflow-{excess}-sealed.json').read_bytes();assert len(raw)==LIMIT+excess;document(raw,True)
    assert not findings[f'seal_{excess}']['reloadable']
  before=editor((base/'boundary-before.editor').read_bytes());after=editor((base/'boundary-after.editor').read_bytes(),not fixed)
  if fixed:
   assert before==after and len(after['history'])==1
   assert (base/'boundary-before.editor').read_bytes()==(base/'boundary-after.editor').read_bytes()
  else:
   assert before['draft']!=after['draft'] and after['history']==[before['draft']]
  for key in ['growth_rejected','growth_preserves_checkpoint','growth_reloadable','preview_preserved','preview_save_original']:assert findings[key]==fixed
  for count in [64,256]:
   states={}
   for name in ['initial','edited','previewed','saved','undone','resumed']:
    folder=base/f'history-{count}'
    raw=(folder/(name+'.editor')).read_bytes();states[name]=editor(raw)
    assert states[name]['draft']==document((folder/(name+'-draft.json')).read_bytes())
    assert states[name]['saved']==document((folder/(name+'-saved.json')).read_bytes())
    for suffix in ['.editor','-draft.json','-saved.json']:
     assert (folder/(name+suffix)).read_bytes()==(root/'parity/old21'/f'history-{count}'/(name+suffix)).read_bytes()
   assert states['initial']['draft']['nodes'][-1]['parameters']['value']=='40'
   assert states['edited']['draft']['nodes'][-1]['parameters']['value']=='999'
   assert states['previewed']['preview'] and states['previewed']['draft']==states['edited']['draft']
   assert states['saved']['saved']==states['saved']['draft'] and not states['saved']['history'] and not states['saved']['preview']
   assert states['undone']==states['resumed'] and states['undone']['draft']['nodes'][-1]['parameters']['value']=='42'
 return {'passed':True,**COUNTS,'equal_valid_editor_outputs':48,'equal_valid_document_outputs':96,'baseline_overflow_and_lost_preview_reproduced':True}
if __name__=='__main__':print(json.dumps(verify(sys.argv[1]),indent=2))
