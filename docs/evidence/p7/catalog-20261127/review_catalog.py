"""Independently verify arena catalog visibility, pages, hashes, read-only snapshots and signed ACL decisions."""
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
def catalog(folder):
 result={}
 for path in sorted(folder.glob('*/*.json')):
  value=path.read_bytes();doc=document(value);m=doc['metadata']
  assert path.parent.name==sha(m['id']['value'].encode()) and path.name==f"{m['version']}-{m['hash']}.json"
  key=(m['id']['value'],m['version']);assert key not in result;result[key]=(doc,value)
 return result
def walk(value):
 if isinstance(value,dict):
  yield value
  for child in value.values():yield from walk(child)
 elif isinstance(value,list):
  for child in value:yield from walk(child)
def review(kind):
 global HASHES
 before=HASHES;folder=ROOT/kind;result=json.loads((folder/'result.json').read_text())
 assert result['passed'] and result['lifecycle']=='completed' and all(result['checks'].values())
 for filename,field in [('runtime-script.mjs','script_sha256'),('server.log','server_log_sha256'),('commands.log','command_log_sha256')]:assert sha((folder/filename).read_bytes())==result[field]
 owner,peer,other,reviewer=result['owners'];ops=json.loads((folder/'ops.json').read_text());assert len(ops)==1 and ops[0]['uuid']==reviewer
 assert re.search(r'allow-real-settlement:\s*false',(folder/'config.yml').read_text())
 initial=catalog(folder/'baseline-published');final=catalog(folder/'final-published')
 assert len(initial)==55 and len(final)==61
 assert all(final[k]==v for k,v in initial.items())
 raw={};records={}
 for name,meta in result['checkpoints'].items():
  value=(folder/'checkpoints'/f'{name}.state').read_bytes();assert sha(value)==meta['sha256'] and meta['domain']=='arena'
  records[name]=editor(value,meta['owner']);raw[name]=value
 assert raw['peer-initial']==raw['peer-final'] and raw['other-initial']==raw['other-final']
 assert raw['owner-regranted']==raw['owner-final']
 key=json.loads((folder/'fixtures/reviewer.json').read_text());assert key['reviewer']==reviewer
 live={}
 for meta in result['releases']:
  value=(folder/'fixtures'/f"{meta['label']}.json").read_bytes();doc=document(value);m=doc['metadata']
  assert sha(value)==meta['file_sha256'] and m['hash']==meta['hash'] and m['author']==meta['author']==owner
  assert final[(m['id']['value'],m['version'])]==(doc,value) and meta['submitter']==owner
  decision(folder,meta['label'],doc,owner,key);live[meta['label']]=doc
 assert set(live)=={'private-granted','public-granted','private-revoked','private-regranted'}
 assert [live[name]['metadata']['permissions'] for name in live]==[
  dict(publicRead=False,allowClone=False,editors=[peer]),dict(publicRead=True,allowClone=False,editors=[peer]),
  dict(publicRead=False,allowClone=False,editors=[]),dict(publicRead=False,allowClone=False,editors=[peer])]
 known={sha(value):value for doc,value in final.values()}
 known.update({sha(value):value for value in raw.values()})
 for path in (folder/'final-player-state').glob('*/*.state'):
  value=path.read_bytes();assert sha(value[:-32])==value[-32:].hex();r=Reader(value[:-32])
  assert (r.num('i'),r.num('i'),r.identity(),r.text(True))==(0x53475053,1,path.parent.name,path.stem)
  for _ in range(r.num('i')):r.text(True);r.take(r.num('i'))
  r.end();known[sha(value)]=value
 for path in (folder/'fixtures').glob('*.decision'):known[sha(path.read_bytes())]=path.read_bytes()
 row_count=0;pageviews={}
 for label,query in result['queries'].items():
  assert query['before']==query['after'];snapshot=query['before'];available=[]
  for path,record in snapshot.items():
   assert record['sha256'] in known,(label,path)
   assert len(known[record['sha256']])==record['bytes']
   if path.startswith('published-designs/'):
    doc=json.loads(known[record['sha256']]);available.append(doc)
  available.sort(key=lambda d:(d['metadata']['id']['value'],tuple(-int(n) for n in d['metadata']['version'].split('.'))))
  latest={}
  for doc in available:latest.setdefault(doc['metadata']['id']['value'],doc)
  visible=[]
  for doc in available:
   m=doc['metadata'];current=latest[m['id']['value']]['metadata'];may_edit=query['actor']==current['author'] or query['actor'] in current['permissions']['editors']
   if m['permissions']['publicRead'] or may_edit:visible.append((doc,m==current,m==current and may_edit))
  total=len(visible);pages=max(1,(total+19)//20);page=query['page']
  assert (total,pages)==(query['total'],query['pages']) and 1<=page<=pages
  expected=[f'已发布竞技规则集 {page}/{pages} | 可见版本 {total}'];rows=visible[(page-1)*20:page*20]
  components=query['components'];events=list(walk(components));commands=[v for v in events if v.get('action') in ['suggest_command','run_command']]
  expected_commands=[]
  for doc,is_latest,editable in rows:
   m=doc['metadata'];playable=m['permissions']['publicRead'] and doc.get('layout') is not None
   expected.append(f"{m['id']['value']}@{m['version']} #{m['hash'][:12]} | {'公开' if m['permissions']['publicRead'] else '私有'} | {'最新' if is_latest else '历史'}"
    +(' | 需升级地图' if doc.get('layout') is None else '')+(' [游玩]' if playable else '')+(' [编辑]' if editable else ''))
   assert any(event.get('action')=='show_text' and event.get('value')==m['hash'] for event in events)
   if playable:expected_commands.append(dict(action='suggest_command',command=f"/genesis arena play {m['id']['value']} {m['version']}"))
   if editable:expected_commands.append(dict(action='suggest_command',command=f"/genesis arena edit {m['id']['value']} {m['version']}"))
  navigation=('[上一页] ' if page>1 else '')+('[下一页]' if page<pages else '')
  if navigation:expected.append(navigation)
  if page>1:expected_commands.append(dict(action='run_command',command=f'/genesis arena releases {page-1}'))
  if page<pages:expected_commands.append(dict(action='run_command',command=f'/genesis arena releases {page+1}'))
  assert query['lines']==expected,(label,query['lines'],expected)
  assert commands==expected_commands,(label,commands,expected_commands)
  row_count+=len(rows);pageviews[label]=query['lines']
 for label,query in result['rejected_queries'].items():
  assert query['lines'] and all(' #' not in line and '已发布竞技规则集 ' not in line for line in query['lines'])
 assert result['queries']['private-other']['total']==57
 assert result['queries']['revoked-peer']['total']==result['queries']['revoked-other']['total']==58
 assert result['queries']['regranted-peer']['total']==61 and result['queries']['regranted-peer']['page']==4
 assert result['queries']['restarted-peer']['lines']==result['queries']['regranted-peer']['lines']
 assert result['queries']['restarted-other']['lines']==result['queries']['revoked-other']['lines']
 assert len(result['lifecycles'])==2 and all(life['exit_code']==0 and not life['signal'] for life in result['lifecycles'])
 assert result['fixture_process']['exit_code']==0
 report=dict(consistent=True,player_checkpoints=len(raw),canonical_design_hashes=HASHES-before,signed_decisions=len(live),
  baseline_published_versions=len(initial),final_published_versions=len(final),verified_pages=len(pageviews),verified_rows=row_count,
  rejected_queries=len(result['rejected_queries']),query_records_and_mtimes_unchanged=True)
 (folder/'independent-review.json').write_text(json.dumps(report,indent=2)+'\n');return report,raw,final,pageviews
if __name__=='__main__':
 kinds=sys.argv[1:] or ['paper','folia'];assert kinds and len(set(kinds))==len(kinds) and set(kinds)<={'paper','folia'}
 reviews={kind:review(kind) for kind in kinds}
 if len(reviews)==2:
  assert reviews['paper'][1:]==reviews['folia'][1:]
  (ROOT/'independent-review.json').write_text(json.dumps(dict(consistent=True,corresponding_records_releases_and_pages_identical=True,servers={k:v[0] for k,v in reviews.items()}),indent=2)+'\n')
 print(json.dumps(dict(consistent=True,servers={k:v[0] for k,v in reviews.items()})))
