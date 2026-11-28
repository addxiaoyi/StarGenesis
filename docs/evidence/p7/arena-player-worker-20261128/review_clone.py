"""Independently verify arena cloning, source provenance, target versions and signed publications."""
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
def ref(doc):
 m=doc['metadata'];return dict(id=m['id'],version=m['version'],hash=m['hash'])
def clone(doc,source,actor,version):
 assert body(doc)==body(source)
 m=doc['metadata'];assert m['author']==actor and m['id']==dict(value='genesis:arena/player/'+actor.replace('-','')) and m['version']==version
 assert m['permissions']==dict(publicRead=False,allowClone=False,editors=[]) and m['dependencies']==[ref(source)]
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
  value=(folder/'fixtures'/f"{meta['label']}.json").read_bytes();doc=document(value);m=doc['metadata']
  assert sha(value)==meta['file_sha256'] and m['hash']==meta['hash'] and m['author']==meta['author'] and m['version']==meta['version']
  decision(folder,meta['label'],doc,meta['submitter'],key);releases[meta['label']]=doc
 assert {k:v['metadata']['version'] for k,v in releases.items()}=={
  'peer-personal-0':'1.0.0','other-personal-0':'1.0.0','source-private-1':'1.0.1','source-readonly-2':'1.0.2','source-cloneable-3':'1.0.3',
  'peer-granted-1':'1.0.1','peer-collaborated-2':'1.0.2','peer-clone-3':'1.0.3','source-private-5':'1.0.5','other-clone-1':'1.0.1'}
 starter=document((ROOT/'source/stargenesis-design/src/main/resources/examples/arena_ruleset-v2.json').read_bytes())
 legacy=document((ROOT/'source/stargenesis-design/src/main/resources/examples/arena_ruleset.json').read_bytes())
 all_sources={d['metadata']['hash']:d for d in [starter,legacy,*releases.values()]}
 for record in records.values():
  for doc in [record['saved'],record['draft'],record['persisted'],*record['history']]:
   for dependency in doc['metadata']['dependencies']:
    source=all_sources[dependency['hash']];assert dependency==ref(source)
    assert source['metadata']['permissions']['publicRead'] and source['metadata']['permissions']['allowClone']
 for label,doc in releases.items():
  assert doc['metadata']['author']==(owner if label.startswith('source-') else other if label.startswith('other-') else peer)
  assert next(meta['submitter'] for meta in result['releases'] if meta['label']==label)==(other if label=='peer-collaborated-2' else doc['metadata']['author'])
 source=releases['source-cloneable-3'];withdrawn=releases['source-private-5'];copied=releases['peer-clone-3']
 assert source['metadata']['permissions']==dict(publicRead=True,allowClone=True,editors=[other])
 assert withdrawn['metadata']['permissions']==dict(publicRead=False,allowClone=False,editors=[other]) and body(withdrawn)==body(source)
 assert body(source)['width']==17 and body(source)['layout']['teams'][0]['spawns'][0]==dict(x=2,y=0)
 assert records['owner-source']['persisted']==source and records['owner-private-latest']['persisted']==withdrawn
 initial=records['peer-initial']['persisted'];assert initial==releases['peer-personal-0']
 assert records['peer-pending']['persisted']==initial and records['peer-pending']['draft']['width']==17
 assert records['peer-granted']['persisted']==releases['peer-granted-1']
 assert records['other-foreign-saved']['persisted']==releases['peer-collaborated-2']
 draft=records['peer-clone-draft'];clone(draft['draft'],source,peer,'1.0.3')
 assert draft['saved']==draft['draft'] and draft['history']==[] and draft['preview'] is None and draft['persisted']==releases['peer-granted-1']
 saved=records['peer-clone-saved'];assert saved['saved']==saved['draft']==saved['persisted']==copied;clone(copied,source,peer,'1.0.3')
 held=records['other-clone-draft'];clone(held['draft'],source,other,'1.0.1')
 assert held['saved']==held['draft'] and not held['history'] and held['preview'] is None and held['persisted']==releases['peer-collaborated-2']
 assert raw['other-clone-draft']==raw['other-recovered'] and raw['peer-pending-crash']==raw['peer-recovered']
 pending=records['peer-pending-crash'];assert pending['draft']['width']==18 and pending['persisted']==copied and pending['history']==[copied]
 restored=records['peer-recovered-undo'];assert restored['saved']==restored['draft']==restored['persisted']==copied and not restored['history']
 other_saved=records['other-clone-saved'];assert other_saved['persisted']==other_saved['draft']==releases['other-clone-1'];clone(other_saved['persisted'],source,other,'1.0.1')
 old=records['other-legacy-draft'];clone(old['draft'],legacy,other,'1.0.2');assert old['persisted']==releases['other-clone-1'] and old['saved']==old['draft'] and not old['history']
 upgraded=records['other-legacy-upgraded'];assert upgraded['draft']==upgraded['saved']==upgraded['persisted']
 assert upgraded['draft']['metadata']['schemaVersion']==2 and upgraded['draft']['metadata']['version']=='1.0.3'
 assert upgraded['draft']['metadata']['dependencies']==[ref(legacy)] and upgraded['draft']['layout'] is not None
 confirmation=result['views']['confirmation'][4];assert owner in confirmation and source['metadata']['hash'] in confirmation and ('genesis:arena/player/'+peer.replace('-','')+'@1.0.1') in confirmation
 assert ('genesis:arena/player/'+peer.replace('-','')+'@1.0.4') in result['views']['unconfirmed-crash'][4]
 for label,view in result['catalog'].items():
  serialized=json.dumps(view['components'],ensure_ascii=False);lines=view['lines'];sid=source['metadata']['id']['value']
  assert f"/genesis arena clone {sid} 1.0.3" in serialized
  assert any(line.startswith(sid+'@1.0.3 ') and '[复制]' in line and '[编辑]' not in line for line in lines)
  assert all('[复制]' not in line for line in lines if line.startswith(sid+'@1.0.2 '))
  if label=='private-latest':assert all(not line.startswith(sid+'@1.0.5 ') for line in lines)
 assert len(result['lifecycles'])==2 and result['lifecycles'][0]['signal']=='SIGKILL' and result['lifecycles'][1]['exit_code']==0
 report=dict(consistent=True,player_checkpoints=len(raw),canonical_design_hashes=HASHES-before,signed_decisions=len(releases),published_versions=len(releases),
  private_clone_with_exact_provenance=True,saved_design_preserved_until_explicit_save=True,concurrent_personal_version_rechecked=True,
  historical_license_preserved=True,recovered_undo_and_unconfirmed_menu=True,legacy_upgrade_retains_source=True)
 (folder/'independent-review.json').write_text(json.dumps(report,indent=2)+'\n');return report,raw,releases,result['catalog']
if __name__=='__main__':
 kinds=sys.argv[1:] or ['paper','folia'];assert kinds and len(set(kinds))==len(kinds) and set(kinds)<={'paper','folia'}
 reviews={kind:review(kind) for kind in kinds}
 if len(reviews)==2:
  assert reviews['paper'][1:]==reviews['folia'][1:]
  (ROOT/'independent-review.json').write_text(json.dumps(dict(consistent=True,corresponding_records_releases_and_catalogs_identical=True,servers={k:v[0] for k,v in reviews.items()}),indent=2)+'\n')
 print(json.dumps(dict(consistent=True,servers={k:v[0] for k,v in reviews.items()})))
