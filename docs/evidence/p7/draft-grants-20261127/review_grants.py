"""Independent grant/revoke draft preservation, signed publication and old-JAR regression verification."""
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
def permission_save(before,after,editors):
 draft=before['draft'];doc=after['persisted'];a=draft['metadata'];b=doc['metadata']
 assert body(draft)==body(doc)
 for field in ['id','schemaVersion','author','source','dependencies']:assert a[field]==b[field]
 major,minor,patch=map(int,a['version'].split('.'));assert b['version']==f'{major}.{minor}.{patch+1}'
 assert b['permissions']==dict(publicRead=a['permissions']['publicRead'],allowClone=a['permissions']['allowClone'],editors=sorted(editors))
 assert after['saved']==after['draft']==doc and not after['history'] and after['preview'] is None
 return doc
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
 key=json.loads((folder/'fixtures/reviewer.json').read_text());assert key['reviewer']==reviewer
 releases={}
 for meta in result['releases']:
  label=meta['label'];value=(folder/'fixtures'/f'{label}.json').read_bytes();doc=document(value);m=doc['metadata']
  assert sha(value)==meta['file_sha256'] and m['hash']==meta['hash'] and m['author']==meta['author'] and m['version']==meta['version']
  assert value==(folder/'published-designs'/sha(m['id']['value'].encode())/f"{m['version']}-{m['hash']}.json").read_bytes()
  decision(folder,label,doc,meta['submitter'],key,'');releases[label]=doc
 transitions=[('owner-before-grant','owner-granted',[other],'source-granted'),
  ('owner-before-revoke','owner-revoked',[],'source-revoked'),
  ('other-personal-pending','other-personal-granted',[peer],'other-personal'),
  ('owner-before-retry','owner-retry-saved',[peer],'source-retry'),
  ('owner-recovered','owner-recovered-grant',[peer,other],'source-recovered'),
  ('other-before-revoke','other-personal-revoked',[],'other-revoked'),
  ('peer-legacy-pending','peer-legacy-granted',[other],'peer-legacy')]
 assert set(releases)=={t[3] for t in transitions}
 for previous,current,editors,label in transitions:assert permission_save(records[previous],records[current],editors)==releases[label]
 first=records['owner-before-grant'];assert first['persisted']['width']==16 and first['draft']['width']==17
 assert first['draft']['metadata']['permissions']==dict(publicRead=True,allowClone=True,editors=[])
 assert first['persisted']['metadata']['permissions']==dict(publicRead=False,allowClone=False,editors=[])
 red=lambda doc:next(t for t in doc['layout']['teams'] if t['id']=='red')['spawns'][0]
 assert red(first['draft'])==dict(x=2,y=0) and red(releases['source-revoked'])==dict(x=3,y=0)
 foreign=records['other-foreign-saved']['persisted'];assert foreign['metadata']['author']==owner and other in foreign['metadata']['permissions']['editors']
 selected=records['other-personal-pending'];assert selected['persisted']==foreign and selected['draft']['metadata']['author']==other
 assert selected['draft']['metadata']['id']==dict(value='genesis:arena/player/'+other.replace('-',''))
 assert selected['draft']['metadata']['dependencies']==[ref(releases['source-granted'])]
 assert body(selected['draft'])==body(releases['source-granted']) and selected['preview'] is None and not selected['history']
 invalid=records['owner-invalid-draft'];assert invalid['persisted']==releases['source-revoked'] and red(invalid['draft'])==dict(x=15,y=15)
 valid=records['owner-valid-before-faults'];assert valid['draft']==valid['persisted']==releases['source-revoked']
 assert records['owner-before-retry']['draft']['width']==18 and releases['source-retry']['width']==18
 assert raw['owner-before-crash']==raw['owner-recovered'] and red(records['owner-recovered']['draft'])==dict(x=4,y=0)
 assert records['owner-recovered']['persisted']==releases['source-retry']
 assert red(releases['other-revoked'])==dict(x=5,y=0) and releases['other-revoked']['metadata']['dependencies']==[ref(releases['source-granted'])]
 starter=document((ROOT/'source/stargenesis-design/src/main/resources/examples/arena_ruleset-v2.json').read_bytes())
 legacy=document((ROOT/'source/stargenesis-design/src/main/resources/examples/arena_ruleset.json').read_bytes())
 old=records['peer-legacy-pending'];assert old['draft']['metadata']['schemaVersion']==1 and old['persisted']['metadata']['schemaVersion']==2
 assert body(old['draft'])==body(releases['peer-legacy'])==body(legacy)
 sources={d['metadata']['hash']:d for d in [starter,legacy,*releases.values()]}
 for r in records.values():
  for doc in [r['saved'],r['draft'],r['persisted'],*r['history']]:
   for dep in doc['metadata']['dependencies']:
    source=sources[dep['hash']];assert dep==ref(source) and source['metadata']['permissions']['publicRead'] and source['metadata']['permissions']['allowClone']
 assert len(result['lifecycles'])==2 and result['lifecycles'][0]['signal']=='SIGKILL' and result['lifecycles'][1]['exit_code']==0
 report=dict(consistent=True,player_checkpoints=len(raw),canonical_design_hashes=HASHES-before,signed_decisions=len(releases),
  current_draft_body_sharing_version_and_dependencies_preserved=True,personal_copy_over_revoked_foreign_save=True,
  invalid_map_failure_and_recovered_current_draft=True,legacy_copy_permission_save=True)
 (folder/'independent-review.json').write_text(json.dumps(report,indent=2)+'\n');return report,raw,releases
def reproduce():
 folder=ROOT/'before';r=json.loads((folder/'result.json').read_text());owner=r['owners'][0]
 assert not r['passed'] and r['lifecycle']=='completed' and 'AssertionError' in r['error'] and 'assertPermissionSave' in r['error']
 pending=record((folder/'checkpoints/owner-before-grant.state').read_bytes(),owner)
 after=record((folder/'player-state'/owner/'arena.state').read_bytes(),owner)
 assert pending['draft']['width']==17 and after['persisted']['width']==16
 assert body(after['persisted'])==body(pending['persisted'])!=body(pending['draft'])
 assert after['persisted']['metadata']['permissions']==dict(publicRead=False,allowClone=False,editors=[r['owners'][2]])
 assert pending['draft']['metadata']['permissions']==dict(publicRead=True,allowClone=True,editors=[])
 result=dict(reproduced=True,old_plugin_sha256=r['plugin_sha256'],draft_width_before=17,saved_width_after=16,old_command_discarded_pending_map_sharing_and_version=True)
 (folder/'independent-review.json').write_text(json.dumps(result,indent=2)+'\n');return result
if __name__=='__main__':
 kinds=sys.argv[1:] or ['paper','folia'];assert kinds and len(set(kinds))==len(kinds) and set(kinds)<={'paper','folia'}
 previous=reproduce();reviews={kind:review(kind) for kind in kinds}
 if len(reviews)==2:
  assert reviews['paper'][1:]==reviews['folia'][1:]
  (ROOT/'independent-review.json').write_text(json.dumps(dict(consistent=True,old_regression=previous,corresponding_records_and_releases_identical=True,servers={k:v[0] for k,v in reviews.items()}),indent=2)+'\n')
 print(json.dumps(dict(consistent=True,old_regression=previous,servers={k:v[0] for k,v in reviews.items()})))
