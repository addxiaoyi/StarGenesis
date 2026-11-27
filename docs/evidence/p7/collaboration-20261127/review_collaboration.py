"""Independently verify arena collaboration snapshots, source provenance and signed decisions."""
from pathlib import Path
import base64,copy,hashlib,json,re,struct,sys,uuid
from cryptography.hazmat.primitives.serialization import load_der_public_key
ROOT=Path(__file__).resolve().parent
HASHES=0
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
def editor(value,actor):
 assert sha(value[:-32])==value[-32:].hex();r=Reader(value[:-32])
 assert (r.num('i'),r.num('i'),r.identity(),r.text(True))==(0x53475053,1,actor,'arena')
 fields={}
 for _ in range(r.num('i')):
  key=r.text(True);assert key not in fields;fields[key]=r.take(r.num('i'))
 r.end();encoded=fields['arena-editor-checkpoint-v1'];assert len(encoded)<=1048576
 r=Reader(encoded);assert (r.num('i'),r.num('i'),r.identity())==(0x53474131,1,actor)
 n=r.num('i');assert 0<=n<=32
 saved,draft=document(r.text()),document(r.text());preview=document(r.text()) if r.num('?') else None
 history=[document(r.text()) for _ in range(n)];r.end();persisted=document(fields['arena-ruleset-saved-v1'])
 for doc in [saved,draft,persisted,*history]:
  m=doc['metadata'];assert doc['kind']=='ARENA_RULESET'
  assert actor==m['author'] or actor in m['permissions']['editors']
  assert m['dependencies']==[dict(id=dict(value='genesis:arena_ruleset'),version='1.1.0',hash='1d8da37a1ee1155b5dbabb14f5b281cbf1f09de2f74cf136141ea4c3bd9e4ada')]
  assert m['id']==dict(value='genesis:arena/player/'+m['author'].replace('-',''))
 assert saved['metadata']['id']==draft['metadata']['id'] and saved['metadata']['author']==draft['metadata']['author']
 if preview:assert preview==draft
 return dict(saved=saved,draft=draft,preview=preview,history=history,persisted=persisted)
def body(doc):return {k:v for k,v in doc.items() if k!='metadata'}
def decision(folder,label,doc,submitter,key):
 statement=json.loads((folder/'fixtures'/f'{label}-approval.json').read_text());reviewer=key['reviewer']
 assert statement['hash']==doc['metadata']['hash'] and statement['reviewer']==reviewer
 public=base64.b64decode(key['publicKeyBase64'],validate=True);signature=base64.b64decode(statement['signatureBase64'],validate=True)
 assert sha(public)==key['keyFingerprint']==statement['keyFingerprint']
 load_der_public_key(public).verify(signature,f"StarGenesis/ArenaReviewDecision/1\n{statement['hash']}\n{reviewer}\nAPPROVE\n".encode())
 value=(folder/'fixtures'/f'{label}.decision').read_bytes();assert len(value)<=2048 and sha(value[:-32])==value[-32:].hex()
 r=Reader(value[:-32]);assert (r.num('i'),r.num('i'))==(0x53475231,3)
 assert r.take(32).hex()==statement['hash'] and r.num('B')==1
 assert (r.identity(),r.identity())==(submitter,reviewer);assert r.num('q')>0
 assert (r.text(True),r.text(True),r.text(True))==('','',key['keyFingerprint'])
 assert r.take(r.num('H'))==public and r.take(r.num('H'))==signature;r.end()
def review(kind):
 global HASHES
 before=HASHES;folder=ROOT/kind;result=json.loads((folder/'result.json').read_text())
 assert result['passed'] and result['lifecycle']=='completed' and all(result['checks'].values())
 for filename,field in [('runtime-script.mjs','script_sha256'),('server.log','server_log_sha256'),('commands.log','command_log_sha256')]:assert sha((folder/filename).read_bytes())==result[field]
 owner,peer,other,reviewer=result['owners'];ops=json.loads((folder/'ops.json').read_text());assert len(ops)==1 and ops[0]['uuid']==reviewer
 assert re.search(r'allow-real-settlement:\s*false',(folder/'config.yml').read_text())
 raw={};records={}
 for name,meta in result['checkpoints'].items():
  value=(folder/'checkpoints'/f'{name}.state').read_bytes();assert sha(value)==meta['sha256'] and meta['domain']=='arena'
  records[name]=editor(value,meta['owner']);raw[name]=value
 key=json.loads((folder/'fixtures/reviewer.json').read_text());assert key['reviewer']==reviewer
 releases={}
 for meta in result['releases']:
  value=(folder/'fixtures'/f"{meta['label']}.json").read_bytes();doc=document(value)
  assert sha(value)==meta['file_sha256'] and doc['metadata']['hash']==meta['hash'] and doc['metadata']['author']==meta['author']
  decision(folder,meta['label'],doc,meta['submitter'],key);releases[meta['label']]=doc
 assert {k:v['metadata']['version'] for k,v in releases.items()}=={'personal-0':'1.0.0','granted-1':'1.0.1','collaboration-2':'1.0.2','revoked-4':'1.0.4','regranted-5':'1.0.5','revoked-6':'1.0.6'}
 personal=releases['personal-0'];source=releases['granted-1'];collaboration=releases['collaboration-2']
 assert personal==records['peer-initial']['persisted'] and source==records['owner-granted']['persisted']
 initial=records['owner-initial']['persisted'];assert body(source)==body(initial)
 permissions=dict(publicRead=False,allowClone=False,editors=[peer])
 for name in ['granted-1','collaboration-2','regranted-5']:
  assert releases[name]['metadata']['author']==owner and releases[name]['metadata']['permissions']==permissions
 for name in ['revoked-4','revoked-6']:
  assert releases[name]['metadata']['author']==owner and releases[name]['metadata']['permissions']==dict(publicRead=False,allowClone=False,editors=[])
 pending=records['peer-personal-pending'];assert pending['draft']['width']==17 and pending['persisted']==personal
 changed=records['peer-before-confirm'];assert changed['draft']['layout']['teams'][0]['spawns'][0]==dict(x=1,y=0) and changed['persisted']==personal
 draft=records['peer-collaboration-draft'];assert draft['saved']==source and draft['persisted']==personal and draft['history']==[source] and not draft['preview']
 assert body(draft['draft'])==body(source) and draft['draft']['metadata']['version']=='1.0.2' and draft['draft']['metadata']['author']==owner
 view=result['views']['confirmation'][4];assert owner in view and source['metadata']['hash'] in view and '1.0.1 → 草稿 1.0.2' in view
 expected=copy.deepcopy(body(initial));expected['layout']['teams'][0]['spawns'][0]=dict(x=2,y=0)
 assert body(collaboration)==expected and records['peer-collaboration-saved']['persisted']==collaboration
 assert records['peer-collaboration-saved']['saved']==collaboration and records['peer-collaboration-saved']['draft']==collaboration
 adopted=records['owner-adopted'];assert adopted['persisted']['metadata']['version']=='1.0.3' and body(adopted['persisted'])==expected
 for name in ['revoked-4','regranted-5','revoked-6']:assert body(releases[name])==expected
 held=records['peer-before-live-revoke'];assert held['saved']==releases['regranted-5'] and held['persisted']==collaboration
 assert held['draft']['metadata']['version']=='1.0.6' and held['draft']['metadata']['permissions']==permissions
 reset=records['peer-personal-reset-draft'];assert reset['persisted']==collaboration and reset['saved']==reset['draft'] and body(reset['draft'])==body(personal)
 assert reset['draft']['metadata']['author']==peer and reset['draft']['metadata']['version']=='1.0.1'
 reset_saved=records['peer-personal-reset-saved']['persisted'];assert reset_saved==reset['draft']
 crash=records['peer-pending-crash'];assert crash['persisted']==reset_saved and crash['draft']['width']==17 and crash['history']==[reset_saved]
 assert raw['peer-pending-crash']==raw['peer-recovered'] and raw['owner-unconfirmed-crash']==raw['owner-recovered']
 assert records['owner-recovered']['persisted']==records['owner-recovered']['draft']==releases['revoked-6']
 restored=records['peer-recovered-undo'];assert restored['draft']==restored['saved']==restored['persisted']==reset_saved and not restored['history']
 assert result['lifecycles'][0]['signal']=='SIGKILL' and result['lifecycles'][1]['exit_code']==0
 report=dict(consistent=True,player_checkpoints=len(raw),canonical_design_hashes=HASHES-before,signed_decisions=len(releases),published_versions=len(releases),
  saved_design_preserved_until_explicit_save=True,collaboration_retains_author=True,reset_uses_latest_personal_version=True,recovered_undo=True,unconfirmed_switch_not_persisted=True)
 (folder/'independent-review.json').write_text(json.dumps(report,indent=2)+'\n');return report,raw,releases
if __name__=='__main__':
 kinds=sys.argv[1:] or ['paper','folia'];assert kinds and len(set(kinds))==len(kinds) and set(kinds)<={'paper','folia'}
 reviews={kind:review(kind) for kind in kinds}
 if len(reviews)==2:
  assert reviews['paper'][1:]==reviews['folia'][1:]
  (ROOT/'independent-review.json').write_text(json.dumps(dict(consistent=True,corresponding_records_and_releases_identical=True,servers={k:v[0] for k,v in reviews.items()}),indent=2)+'\n')
 print(json.dumps(dict(consistent=True,servers={k:v[0] for k,v in reviews.items()})))
