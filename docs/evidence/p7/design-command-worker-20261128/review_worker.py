"""Independent shared-command store/signature review. Uses only archived bytes and public keys."""
import base64,hashlib,json,re,struct
from pathlib import Path
from cryptography.hazmat.primitives.serialization import load_der_public_key
from review_crypto import key_record,artifact
from review_candidates import pending
from review_editors import Reader,document
sha=lambda raw:hashlib.sha256(raw).hexdigest()
STAGES=['publisher-trust','publisher-keys','publisher-revoke','reviewer-trust','reviewer-list','reviewer-revoke','archive-import','archive-list','archive-inspect','library','arena-import','review-pending','review-candidate','review-approve','release-publish','review-reject','review-decisions','review-decision','review-recover','release-list','release-play']

def signed_decision(path,docs,publisher,reviewer):
 raw=path.read_bytes();assert sha(raw[:-32])==raw[-32:].hex();r=Reader(raw[:-32])
 assert (r.number(),r.number())==(0x53475231,3)
 digest=r.take(32).hex();flag=r.number('B');assert flag in [0,1];outcome='APPROVE' if flag else 'REJECT'
 submitter,judge=r.identity(),r.identity();assert r.number('q')>0
 reason,author_key,reviewer_key=r.text(True),r.text(True),r.text(True)
 key=r.take(r.number('H'));signature=r.take(r.number('H'));r.end()
 assert digest==path.stem and docs[digest]['metadata']['author']==submitter==publisher['author']
 assert judge==reviewer['reviewer'] and author_key==publisher['keyFingerprint']
 assert reviewer_key==reviewer['keyFingerprint']==sha(key) and key==base64.b64decode(reviewer['publicKeyBase64'])
 assert len(signature)==64
 load_der_public_key(key).verify(signature,f'StarGenesis/ArenaReviewDecision/1\n{digest}\n{judge}\n{outcome}\n{reason}'.encode())
 assert reason==('' if flag else 'Adjust the map before release')
 return dict(hash=digest,outcome=outcome,reason=reason,submitter=submitter,reviewer=judge)

def room(path,docs,owners):
 raw=path.read_bytes();assert sha(raw[:-32])==raw[-32:].hex();r=Reader(raw[:-32]);assert r.number()==2
 assert r.identity()==path.stem;assert r.identity()==owners[1]
 identity,version,digest=r.text(True),r.text(True),r.take(32).hex();doc=docs[digest];m=doc['metadata']
 assert (identity,version)==(m['id']['value'],m['version'])
 assert (r.number('B'),r.number('B'),r.number('B'),r.number('q'))==(0,0,0,0)
 state_hash=r.take(32).hex();positions={}
 for _ in range(r.number('B')):
  slot=r.text(True);assert slot not in positions;positions[slot]=[r.number(),r.number()]
 teams={}
 for _ in range(r.number('B')):
  team=r.text(True);assert team not in teams;teams[team]=r.number('q')
 assert r.number('q')==0;r.end()
 assert positions=={f"{team['id']}:{i+1}":[cell['x'],cell['y']] for team in doc['layout']['teams'] for i,cell in enumerate(team['spawns'])}
 assert teams=={team['id']:0 for team in doc['layout']['teams']}
 encoded=bytearray()
 def num(fmt,*v):encoded.extend(struct.pack('>'+fmt,*v))
 def text(v):b=v.encode('ascii');num('H',len(b));encoded.extend(b)
 for v in ['arena/1',identity,version,digest]:text(v)
 num('qqii',doc['durationSteps'],0,doc['width'],doc['height'])
 num('i',len(doc['layout']['obstacles']))
 for cell in doc['layout']['obstacles']:num('ii',cell['x'],cell['y'])
 num('ii',['ANY','ALL'].index(doc['victory']['combination']),len(doc['victory']['conditions']))
 for condition in doc['victory']['conditions']:num('ii',['CONTROLLED_OBJECTIVES','OBJECTIVE_POINTS'].index(condition['metric']),condition['threshold'])
 num('iii',0,0,len(positions))
 for slot,(x,y) in sorted(positions.items()):text(slot);text(slot.split(':')[0]);num('ii',x,y)
 num('i',len(teams))
 for team in sorted(teams):text(team);num('iq',0,0)
 num('i',len(doc['layout']['objectives']))
 for cell in doc['layout']['objectives']:num('ii?',cell['x'],cell['y'],False)
 assert sha(encoded)==state_hash
 return digest

def review(folder,result):
 folder=Path(folder);fixtures=folder/'fixtures';data=folder/'plugins/StarGenesis'
 publisher=json.loads((fixtures/'publisher.json').read_text());reviewer=json.loads((fixtures/'reviewer.json').read_text())
 docs={};counts=dict(packages=0,trust_records=0,submissions=0,decisions=0,releases=0,rooms=0,snapshots=0)
 for name in ['blueprint','arena-a','arena-b','arena-c']:
  path=fixtures/(name+'.json')
  if not path.exists():continue
  doc=document(path.read_bytes());docs[doc['metadata']['hash']]=doc
  assert path.read_bytes()==json.dumps(doc,ensure_ascii=False,sort_keys=True,separators=(',',':')).encode()
  artifact(fixtures/(name+'.sgdesign'),doc,publisher['author'],base64.b64decode(publisher['publicKeyBase64']));counts['packages']+=1
 for name,expected in result['snapshots'].items():
  files={str(p.relative_to(folder/'snapshots'/name)):sha(p.read_bytes()) for p in (folder/'snapshots'/name).rglob('*') if p.is_file()}
  assert files==expected,name;counts['snapshots']+=1
 for p in sorted(folder.rglob('*')):
  if not p.is_file() or not (p.is_relative_to(data) or p.is_relative_to(folder/'snapshots')):continue
  if p.suffix=='.key':
   rev=p.parent.name=='arena-review-trust';info=reviewer if rev else publisher;identity=info['reviewer' if rev else 'author']
   key_record(p,identity,base64.b64decode(info['publicKeyBase64']),0x53475254 if rev else 0x53475431);assert p.stem==identity;counts['trust_records']+=1
  elif p.suffix=='.sgdesign':
   raw=p.read_bytes();r=Reader(raw);r.take(4+1+16+64);r.take(r.number('H'));doc=document(r.take(r.number()));assert doc['metadata']['hash'] in docs
   artifact(p,doc,publisher['author'],base64.b64decode(publisher['publicKeyBase64']));counts['packages']+=1
   if p.parent.name=='design-library':assert p.stem==sha(raw)
  elif p.suffix=='.submission':
   sub=pending(p.read_bytes());assert sub['doc']==docs[p.stem] and sub['submitter']==publisher['author'] and sub['fingerprint']==publisher['keyFingerprint'];counts['submissions']+=1
  elif p.suffix=='.decision':signed_decision(p,docs,publisher,reviewer);counts['decisions']+=1
  elif p.suffix=='.json' and 'published-designs' in p.parts:
   doc=document(p.read_bytes());m=doc['metadata'];assert p.parent.name==sha(m['id']['value'].encode()) and p.name==m['version']+'-'+m['hash']+'.json';counts['releases']+=1
  elif p.suffix=='.match':room(p,docs,result['owners']);counts['rooms']+=1
 if result['lifecycle']=='completed':
  log=(folder/'server.log').read_text();baseline=result['baseline']
  for stage in STAGES:
   def marker(kind):
    matches=list(re.finditer(r'SGDESIGNWORKER '+kind+' '+stage+r'(?=\s|$)',log));assert len(matches)==1,(stage,kind);return matches[0].start()
   release=marker('RELEASED');assert marker('HELD')<release
   for kind in ['HEARTBEAT','ENTITY']:assert (marker(kind)<release)==(not baseline),(stage,kind)
   if not baseline:assert re.search(r'SGDESIGNWORKER HELD '+stage+r' .*global=false thread=StarGenesis-design-commands-storage',log)
  decisions=[signed_decision(p,docs,publisher,reviewer) for p in sorted((data/'arena-reviews/decisions').glob('*.decision'))]
  assert len(decisions)==3 and sum(d['outcome']=='APPROVE' for d in decisions)==2
  by_name={d['metadata']['id']['value']:h for h,d in docs.items()}
  assert len(list((data/'arena-reviews/pending').glob('*.submission')))==0
  published=[document(p.read_bytes()) for p in (data/'published-designs').rglob('*.json')]
  assert {d['metadata']['hash'] for d in published if d['metadata']['id']['value'].startswith('worker:')}=={by_name['worker:arena-a'],by_name['worker:arena-b']}
  snapshots=result['snapshots'];before=snapshots['review-approve'];held=dict(snapshots['held-release-publish'])
  assert held.pop('arena-reviews/decisions/'+by_name['worker:arena-b']+'.decision');assert held==before
  if not baseline:
   for name in ['after-revoked','after-expiry','after-disconnect','after-shutdown','recovered']:assert snapshots[name]==snapshots['after-commands'],name
   final=dict(snapshots['final']);original=dict(snapshots['after-commands']);original.pop('design-trust/'+publisher['author']+'.key');assert final==original
   assert not (data/'design-trust'/f"{publisher['author']}.key").exists()
   assert log.index('SGDESIGNWORKER RELEASED shutdown')<log.index('StarGenesis stopped cleanly',log.index('SGDESIGNWORKER HELD shutdown'))
   assert 'delay_ms=31500' in log and (folder/'commands.log').read_text().count('超过 30 秒')==0 # Console feedback is in server.log.
   assert log.count('超过 30 秒')==2
  return counts,docs,decisions
 return counts,docs,None
