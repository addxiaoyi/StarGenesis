"""Independent arena editor, menu, signed decision and published room evidence review."""
from pathlib import Path
import base64,copy,hashlib,json,re,struct,sys,uuid
from cryptography.hazmat.primitives.serialization import load_der_public_key
ROOT=Path(__file__).resolve().parent
HASHES=0
TEAMS=['red','blue','green','yellow','cyan','white','orange','purple']
def sha(value):return hashlib.sha256(value).hexdigest()
class Reader:
 def __init__(self,value):self.value,self.at=value,0
 def take(self,n):
  assert 0<=n<=len(self.value)-self.at
  value=self.value[self.at:self.at+n];self.at+=n;return value
 def num(self,fmt):return struct.unpack('>'+fmt,self.take(struct.calcsize('>'+fmt)))[0]
 def identity(self):return str(uuid.UUID(bytes=self.take(16)))
 def text(self,short=False):return self.take(self.num('H' if short else 'i')).decode('utf-8')
 def end(self):assert self.at==len(self.value)
def document(value):
 global HASHES
 doc=json.loads(value);plain=copy.deepcopy(doc);digest=plain['metadata'].pop('hash')
 assert sha(json.dumps(plain,sort_keys=True,ensure_ascii=False,separators=(',',':')).encode())==digest
 HASHES+=1;return doc
def envelope(value,owner):
 assert sha(value[:-32])==value[-32:].hex();r=Reader(value[:-32])
 assert (r.num('i'),r.num('i'),r.identity(),r.text(True))==(0x53475053,1,owner,'arena')
 result={}
 for _ in range(r.num('i')):
  key=r.text(True);assert key not in result;result[key]=r.take(r.num('i'))
 r.end();return result
def editor(value,owner):
 fields=envelope(value,owner);encoded=fields['arena-editor-checkpoint-v1'];assert len(encoded)<=1048576
 r=Reader(encoded);assert (r.num('i'),r.num('i'),r.identity())==(0x53474131,1,owner)
 n=r.num('i');assert 0<=n<=32
 saved,draft=document(r.text()),document(r.text());preview=document(r.text()) if r.num('?') else None
 history=[document(r.text()) for _ in range(n)];r.end()
 persisted=document(fields['arena-ruleset-saved-v1'])
 for doc in [saved,draft,persisted,*history]:
  assert doc['kind']=='ARENA_RULESET' and doc['metadata']['author']==owner
  assert doc['metadata']['id']==dict(value='genesis:arena/player/'+owner.replace('-',''))
  assert doc['metadata']['dependencies']==[dict(id=dict(value='genesis:arena_ruleset'),version='1.1.0',hash='1d8da37a1ee1155b5dbabb14f5b281cbf1f09de2f74cf136141ea4c3bd9e4ada')]
 assert saved==persisted
 if preview:assert preview==draft
 return dict(saved=saved,draft=draft,preview=preview,history=history)
def body(doc):return {k:v for k,v in doc.items() if k!='metadata'}
def verify_decision(folder,published,owner,reviewer):
 key=json.loads((folder/'fixtures/reviewer.json').read_text());statement=json.loads((folder/'fixtures/approval.json').read_text())
 assert statement['hash']==published['metadata']['hash'] and statement['reviewer']==key['reviewer']==reviewer
 public=base64.b64decode(key['publicKeyBase64'],validate=True);signature=base64.b64decode(statement['signatureBase64'],validate=True)
 assert sha(public)==key['keyFingerprint']==statement['keyFingerprint']
 signed=f"StarGenesis/ArenaReviewDecision/1\n{statement['hash']}\n{reviewer}\nAPPROVE\n".encode()
 load_der_public_key(public).verify(signature,signed)
 value=(folder/'approval.decision').read_bytes();assert len(value)<=2048 and sha(value[:-32])==value[-32:].hex()
 r=Reader(value[:-32]);assert (r.num('i'),r.num('i'))==(0x53475231,3)
 assert r.take(32).hex()==statement['hash'] and r.num('B')==1
 assert (r.identity(),r.identity())==(owner,reviewer);assert r.num('q')>0
 assert (r.text(True),r.text(True),r.text(True))==('','',key['keyFingerprint'])
 assert r.take(r.num('H'))==public and r.take(r.num('H'))==signature;r.end()
def room_state_hash(doc,positions):
 encoded=bytearray()
 def num(fmt,*v):encoded.extend(struct.pack('>'+fmt,*v))
 def text(v):b=v.encode('ascii');num('H',len(b));encoded.extend(b)
 for v in ['arena/1',doc['metadata']['id']['value'],doc['metadata']['version'],doc['metadata']['hash']]:text(v)
 num('qqii',doc['durationSteps'],0,doc['width'],doc['height'])
 num('i',len(doc['layout']['obstacles']))
 for cell in doc['layout']['obstacles']:num('ii',cell['x'],cell['y'])
 num('ii',['ANY','ALL'].index(doc['victory']['combination']),len(doc['victory']['conditions']))
 for condition in doc['victory']['conditions']:num('ii',['CONTROLLED_OBJECTIVES','OBJECTIVE_POINTS'].index(condition['metric']),condition['threshold'])
 num('iii',0,0,len(positions))
 for slot,(x,y) in sorted(positions.items()):text(slot);text(slot.split(':')[0]);num('ii',x,y)
 num('i',8)
 for team in sorted(TEAMS):text(team);num('iq',0,0)
 num('i',len(doc['layout']['objectives']))
 for cell in doc['layout']['objectives']:num('ii?',cell['x'],cell['y'],False)
 return sha(encoded)
def verify_room(folder,result,doc):
 value=(folder/'published-room.match').read_bytes();assert sha(value[:-32])==value[-32:].hex()
 r=Reader(value[:-32]);assert r.num('i')==2
 assert (r.identity(),r.identity())==(result['room'],result['owners'][0])
 assert (r.text(True),r.text(True),r.take(32).hex())==(doc['metadata']['id']['value'],doc['metadata']['version'],doc['metadata']['hash'])
 assert (r.num('B'),r.num('B'),r.num('B'),r.num('q'))==(0,0,0,0)
 state_hash=r.take(32).hex();positions={};assert r.num('B')==64
 for _ in range(64):
  slot=r.text(True);assert slot not in positions;positions[slot]=[r.num('i'),r.num('i')]
 assert r.num('B')==8
 for team in sorted(TEAMS):assert (r.text(True),r.num('q'))==(team,0)
 assert r.num('q')==0;r.end()
 expected={f"{team['id']}:{i+1}":[cell['x'],cell['y']] for team in doc['layout']['teams'] for i,cell in enumerate(team['spawns'])}
 assert positions==expected and state_hash==room_state_hash(doc,positions)
 slots=sorted(positions)
 for i,view in enumerate(result['rosters']):
  header=f"竞技席位 {i+1}/8 | {result['room']} | revision 0 | 等待加入 | 已入座 0/64 | 房主 {result['owners'][0]}"
  assert view=='\n'.join([header,*[slot+' | 空闲' for slot in slots[i*8:(i+1)*8]]])
 return state_hash
def review(kind):
 global HASHES
 start_hashes=HASHES;folder=ROOT/kind;result=json.loads((folder/'result.json').read_text())
 assert result['passed'] and result['lifecycle']=='completed' and all(result['checks'].values())
 for filename,field in [('runtime-script.mjs','script_sha256'),('server.log','server_log_sha256'),('commands.log','command_log_sha256')]:assert sha((folder/filename).read_bytes())==result[field]
 owner,peer,reviewer=result['owners'];ops=json.loads((folder/'ops.json').read_text());assert len(ops)==1 and ops[0]['uuid']==reviewer
 assert re.search(r'allow-real-settlement:\s*false',(folder/'config.yml').read_text())
 raw={};records={}
 for name,meta in result['checkpoints'].items():
  value=(folder/'checkpoints'/f'{name}.state').read_bytes();assert sha(value)==meta['sha256'] and meta['domain']=='arena'
  records[name]=editor(value,meta['owner']);raw[name]=value
 initial=records['initial']['saved'];full=records['full-draft']['draft']
 expected=copy.deepcopy(body(initial));expected['unitBudget']=64;expected['durationSteps']=100
 expected['layout']['teams']=[dict(id=t,spawns=[dict(x=(i*8+s)%16,y=(i*8+s)//16) for s in range(8)]) for i,t in enumerate(TEAMS)]
 assert body(full)==expected and records['full-draft']['saved']==initial
 assert len(records['budget-draft']['draft']['layout']['teams'])==3 and records['budget-draft']['saved']==initial
 assert records['preview']['preview']==full and records['full-saved']['saved']==full
 labels=['障碍','目标']+[f'{t} 出生位 {s}' for t in TEAMS for s in range(1,10)]
 viewed=[]
 for page in [1,2]:
  view=result['views'][f'palette-{page}'];assert f'元素页 {page}/2' in view[49]
  viewed.extend(v.split('\n')[0] for v in view[:45] if v)
 assert viewed==labels
 selected=result['views']['selected-purple-8'];assert 'purple 出生位 8' in selected[4] and 'X 15 / 15' in selected[4] and 'Y 3 / 15' in selected[4]
 assert 'purple 出生位 8' in selected[21]
 expected['layout']['teams'][-1]['spawns'][-1]=dict(x=14,y=4)
 assert body(records['moved']['draft'])==body(records['undo']['draft'])==body(records['moved-saved']['saved'])==expected
 removed=copy.deepcopy(expected);removed['layout']['teams'][-1]['spawns'].pop(2)
 assert body(records['removed']['draft'])==removed
 pending=copy.deepcopy(expected);pending['layout']['teams'][-1]['spawns'][-1]=dict(x=13,y=4)
 assert body(records['pending']['draft'])==pending and records['pending']['saved']==records['moved-saved']['saved']
 assert len(records['pending']['history'])==1 and raw['pending']==raw['recovered']
 assert records['recovered-undo']['draft']==records['moved-saved']['saved'] and not records['recovered-undo']['history']
 published=document((folder/'published.json').read_bytes());assert published==records['public-saved']['saved'] and body(published)==expected
 assert published['metadata']['permissions']==dict(publicRead=True,allowClone=False,editors=[]) and published['metadata']['version']=='1.0.1'
 verify_decision(folder,published,owner,reviewer);state_hash=verify_room(folder,result,published)
 assert result['lifecycles'][0]['signal']=='SIGKILL' and result['lifecycles'][1]['exit_code']==0
 report=dict(consistent=True,player_checkpoints=len(raw),design_hashes=HASHES-start_hashes,signed_decisions=1,room_checkpoints=1,
  palette_pages=2,tools=74,existing_spawn_tools=64,roster_pages=8,room_state_hash=state_hash,corresponding_saved_and_draft_separated=True)
 (folder/'independent-review.json').write_text(json.dumps(report,indent=2)+'\n');return report,raw,published
if __name__=='__main__':
 kinds=sys.argv[1:] or ['paper','folia'];assert kinds and len(set(kinds))==len(kinds) and set(kinds)<={'paper','folia'}
 reviews={kind:review(kind) for kind in kinds}
 if len(reviews)==2:
  assert reviews['paper'][1:]==reviews['folia'][1:]
  (ROOT/'independent-review.json').write_text(json.dumps(dict(consistent=True,corresponding_records_and_published_design_identical=True,servers={k:v[0] for k,v in reviews.items()}),indent=2)+'\n')
 print(json.dumps(dict(consistent=True,servers={k:v[0] for k,v in reviews.items()})))
