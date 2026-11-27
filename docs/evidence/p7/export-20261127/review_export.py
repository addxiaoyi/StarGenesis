"""Independent arena export/checkpoint hash, author signature and moderation verification."""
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
def record(value,actor):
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
  assert doc['kind']=='ARENA_RULESET';m=doc['metadata'];assert actor==m['author'] or actor in m['permissions']['editors']
 assert saved['metadata']['id']==draft['metadata']['id'] and saved['metadata']['author']==draft['metadata']['author']
 if preview:assert preview==draft
 return dict(saved=saved,draft=draft,preview=preview,history=history,persisted=persisted)
def body(doc):return {k:v for k,v in doc.items() if k!='metadata'}
def ref(doc):
 m=doc['metadata'];return dict(id=m['id'],version=m['version'],hash=m['hash'])
def package(value,publisher):
 r=Reader(value);assert (r.num('i'),r.num('B'),r.identity())==(0x53474431,1,publisher['author'])
 fingerprint=r.take(64).decode('ascii');key=r.take(r.num('H'));assert fingerprint==publisher['keyFingerprint']==sha(key)
 encoded=r.take(r.num('i'));doc=document(encoded);assert doc['metadata']['author']==publisher['author']
 statement=f"StarGenesis/DesignSignature/1\n{publisher['author']}\n{fingerprint}\n{sha(encoded)}".encode()
 load_der_public_key(key).verify(r.take(64),statement);r.end();return doc
def decision(folder,label,doc,submitter,key,publisher_fingerprint):
 statement=json.loads((folder/'fixtures'/f'{label}-approval.json').read_text());reviewer=key['reviewer']
 assert statement['hash']==doc['metadata']['hash'] and statement['reviewer']==reviewer
 public=base64.b64decode(key['publicKeyBase64'],validate=True);signature=base64.b64decode(statement['signatureBase64'],validate=True)
 assert sha(public)==key['keyFingerprint']==statement['keyFingerprint']
 load_der_public_key(public).verify(signature,f"StarGenesis/ArenaReviewDecision/1\n{statement['hash']}\n{reviewer}\nAPPROVE\n".encode())
 value=(folder/'fixtures'/f'{label}.decision').read_bytes();assert len(value)<=2048 and sha(value[:-32])==value[-32:].hex()
 r=Reader(value[:-32]);assert (r.num('i'),r.num('i'))==(0x53475231,3)
 assert r.take(32).hex()==statement['hash'] and r.num('B')==1
 assert (r.identity(),r.identity())==(submitter,reviewer);assert r.num('q')>0
 assert (r.text(True),r.text(True),r.text(True))==('',publisher_fingerprint,key['keyFingerprint'])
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
  records[name]=record(value,meta['owner']);raw[name]=value
 keys={who:json.loads((folder/'fixtures'/f'publisher-{who}.json').read_text()) for who in [0,2]}
 key=json.loads((folder/'fixtures/reviewer.json').read_text());assert key['reviewer']==reviewer
 exports={}
 for label,meta in result['exports'].items():
  value=(folder/'exports'/f'{label}.json').read_bytes();doc=document(value);m=doc['metadata']
  assert sha(value)==meta['sha256'] and m['hash']==meta['hash'] and m['author']==meta['author']
  assert value==(folder/'design-exports'/meta['file']).read_bytes()
  assert value==json.dumps(doc,sort_keys=True,ensure_ascii=False,separators=(',',':')).encode()
  assert m['id']==dict(value='export:'+label) and m['version']=='2.0.0'
  assert meta['file']==f"{m['author']}-arena_ruleset-{m['hash']}.json"
  assert m['permissions']==dict(publicRead=label!='private',allowClone=label!='private',editors=[])
  who=2 if label=='legacy' else 0;assert keys[who]['author']==m['author']==result['owners'][who]
  artifact=(folder/'exports'/f'{label}.sgdesign').read_bytes();assert sha(artifact)==result['signed_exports'][label]
  assert package(artifact,keys[who])==doc;exports[label]=doc
 assert set(exports)=={'private','cloneable','legacy'}
 assert {p.name for p in (folder/'design-exports').iterdir()}=={m['file'] for m in result['exports'].values()}
 releases={}
 for meta in result['releases']:
  label=meta['label'];value=(folder/'fixtures'/f'{label}.json').read_bytes();doc=document(value);m=doc['metadata']
  assert sha(value)==meta['file_sha256'] and m['hash']==meta['hash'] and m['author']==meta['author'] and m['version']==meta['version']
  assert value==(folder/'published-designs'/sha(m['id']['value'].encode())/f"{m['version']}-{m['hash']}.json").read_bytes()
  fingerprint=keys[2 if label=='legacy' else 0]['keyFingerprint'] if label in exports else ''
  decision(folder,label,doc,meta['submitter'],key,fingerprint);releases[label]=doc
 assert set(releases)=={'source','private','cloneable','legacy','peer-copy'}
 for label,doc in exports.items():assert doc==releases[label]
 starter=document((ROOT/'source/stargenesis-design/src/main/resources/examples/arena_ruleset-v2.json').read_bytes())
 legacy=document((ROOT/'source/stargenesis-design/src/main/resources/examples/arena_ruleset.json').read_bytes())
 all_sources={d['metadata']['hash']:d for d in [starter,legacy,*releases.values()]}
 for r in records.values():
  for doc in [r['saved'],r['draft'],r['persisted'],*r['history']]:
   for dependency in doc['metadata']['dependencies']:
    source=all_sources[dependency['hash']];assert dependency==ref(source)
    assert source['metadata']['permissions']['publicRead'] and source['metadata']['permissions']['allowClone']
 collab=records['collaborator-saved'];assert collab['persisted']['metadata']['author']==owner and other in collab['persisted']['metadata']['permissions']['editors']
 baseline=records['owner-saved']['persisted'];pending=records['owner-pending']
 assert baseline==pending['persisted'] and pending['draft']!=baseline
 assert body(baseline)==body(releases['source'])
 assert baseline['metadata']['permissions']['editors']==sorted([peer,other])
 for label in ['private','cloneable']:
  doc=exports[label];assert body(doc)==body(baseline)
  for field in ['author','schemaVersion','source','dependencies']:assert doc['metadata'][field]==baseline['metadata'][field]
  assert len(doc['layout']['teams'])==3 and next(t for t in doc['layout']['teams'] if t['id']=='red')['spawns'][0]==dict(x=2,y=0)
 assert next(t for t in pending['draft']['layout']['teams'] if t['id']=='red')['spawns'][0]==dict(x=3,y=0)
 assert raw['owner-pending']==raw['owner-recovered'] and raw['legacy-saved']==raw['legacy-recovered']
 old=records['legacy-saved']['persisted'];assert old['metadata']['schemaVersion']==1 and body(old)==body(legacy)
 for field in ['author','schemaVersion','source','dependencies']:assert old['metadata'][field]==exports['legacy']['metadata'][field]
 assert body(exports['legacy'])==body(legacy) and old['metadata']['dependencies']==[ref(legacy)]
 copied=records['peer-clone-draft'];m=copied['draft']['metadata']
 assert m['id']==dict(value='genesis:arena/player/'+peer.replace('-','')) and m['author']==peer and m['version']=='1.0.1'
 assert m['permissions']==dict(publicRead=False,allowClone=False,editors=[]) and m['dependencies']==[ref(exports['cloneable'])]
 assert body(copied['draft'])==body(exports['cloneable']) and copied['saved']==copied['draft'] and not copied['history'] and copied['preview'] is None
 assert copied['persisted']!=copied['draft']
 assert records['peer-clone-saved']['persisted']==releases['peer-copy']==copied['draft']
 for label in ['private','cloneable']:
  view=result['views'][label+'-confirmation'];assert baseline['metadata']['hash'] in view[4] and owner in view[4] and exports[label]['metadata']['hash'] in view[4]
 assert len(result['lifecycles'])==2 and result['lifecycles'][0]['signal']=='SIGKILL' and result['lifecycles'][1]['exit_code']==0
 report=dict(consistent=True,player_checkpoints=len(raw),canonical_design_hashes=HASHES-before,signed_author_packages=len(exports),signed_decisions=len(releases),
  exact_export_to_publication=True,review_persists_verified_author_fingerprint=True,collaborator_is_not_author=True,
  source_map_and_dependencies_preserved=True,pending_draft_and_completed_export_recovery=True,legacy_schema_preserved=True)
 (folder/'independent-review.json').write_text(json.dumps(report,indent=2)+'\n');return report,raw,exports,releases
if __name__=='__main__':
 kinds=sys.argv[1:] or ['paper','folia'];assert kinds and len(set(kinds))==len(kinds) and set(kinds)<={'paper','folia'}
 reviews={kind:review(kind) for kind in kinds}
 if len(reviews)==2:
  assert reviews['paper'][1:]==reviews['folia'][1:]
  (ROOT/'independent-review.json').write_text(json.dumps(dict(consistent=True,corresponding_records_exports_and_releases_identical=True,servers={k:v[0] for k,v in reviews.items()}),indent=2)+'\n')
 print(json.dumps(dict(consistent=True,servers={k:v[0] for k,v in reviews.items()})))
