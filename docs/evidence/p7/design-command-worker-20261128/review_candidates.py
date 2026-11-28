"""Independent candidate envelope, complete page, read-only and signature verification."""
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
def pending(value):
 assert len(value)<=262144+256 and sha(value[:-32])==value[-32:].hex()
 r=Reader(value[:-32]);assert (r.num('i'),r.num('i'))==(0x53475231,3)
 submitter=r.identity();fingerprint=r.text(True);timestamp=r.num('q');doc=document(r.text());r.end()
 m=doc['metadata'];assert submitter==m['author'] or submitter in m['permissions']['editors']
 assert fingerprint=='' or re.fullmatch('[0-9a-f]{64}',fingerprint)
 assert timestamp>0
 return dict(doc=doc,submitter=submitter,fingerprint=fingerprint,timestamp=timestamp)
def decision(value,key,submissions):
 assert len(value)<=2048 and sha(value[:-32])==value[-32:].hex()
 r=Reader(value[:-32]);assert (r.num('i'),r.num('i'))==(0x53475231,3)
 digest=r.take(32).hex();approved=r.num('B');assert approved in [0,1]
 submitter,reviewer=r.identity(),r.identity();assert r.num('q')>0
 reason,author_key,reviewer_key=r.text(True),r.text(True),r.text(True)
 public=r.take(r.num('H'));signature=r.take(r.num('H'));r.end()
 assert reviewer==key['reviewer'] and sha(public)==reviewer_key==key['keyFingerprint']
 assert base64.b64encode(public).decode()==key['publicKeyBase64'] and len(signature)==64
 outcome='APPROVE' if approved else 'REJECT'
 load_der_public_key(public).verify(signature,f'StarGenesis/ArenaReviewDecision/1\n{digest}\n{reviewer}\n{outcome}\n{reason}'.encode())
 submission=submissions[digest];assert (submitter,author_key)==(submission['submitter'],submission['fingerprint'])
 assert (not reason) if approved else reason=='Runtime review rejected'
 return digest,outcome

def rows(doc):
 import unicodedata
 m=doc['metadata'];acl=m['permissions']
 source=''.join('\\\\' if c=='\\' else '\\u%04x'%ord(c) if unicodedata.category(c) in ['Cc','Cf'] or ord(c) in [0x2028,0x2029] else c for c in m['source'])
 result=[f"schema={m['schemaVersion']} | width={doc['width']} | height={doc['height']} | durationSteps={doc['durationSteps']} | unitBudget={doc['unitBudget']}",
  'source='+source,f"publicRead={str(acl['publicRead']).lower()} | allowClone={str(acl['allowClone']).lower()} | editors={len(acl['editors'])} | dependencies={len(m['dependencies'])}"]
 result+=['editor='+x for x in sorted(acl['editors'])]
 result+=[f"dependency={d['id']['value']}@{d['version']} #{d['hash']}" for d in m['dependencies']]
 if not doc.get('layout'):return result+['layout=none | victory=none | schema-2 upgrade is explicit']
 layout=doc['layout'];victory=doc['victory'];teams=layout['teams']
 result+=[f"layout | teams={len(teams)} | spawns={sum(len(t['spawns']) for t in teams)} | obstacles={len(layout['obstacles'])} | objectives={len(layout['objectives'])}",f"victory={victory['combination']}"]
 result+=[f"condition={c['metric']} >= {c['threshold']}" for c in victory['conditions']]
 for team in teams:
  result+=[f"team={team['id']} | spawns={len(team['spawns'])}"]
  result+=[f"spawn={team['id']}:{i} x={c['x']} y={c['y']}" for i,c in enumerate(team['spawns'],1)]
 for kind in ['obstacle','objective']:result+=[f"{kind}={i} x={c['x']} y={c['y']}" for i,c in enumerate(layout[kind+'s'],1)]
 return result

def source_wire(value):
 r=Reader(base64.b64decode(value['frame_base64'],validate=True));assert r.num('B')==0x77
 def text():return r.take(r.num('H')).decode('utf-8','surrogatepass').encode('utf-16-le','surrogatepass').decode('utf-16-le')
 kind=r.num('B')
 if kind==8:source=text()
 else:
  assert kind==10 and r.num('B')==8 and text()=='text'
  source=text();assert r.num('B')==0
 assert r.num('B')==0;r.end();assert source.startswith('source=') and source==value['text'];return source

def connected(doc):
 from collections import deque
 layout=doc['layout'];cells=lambda cs:{(c['x'],c['y']) for c in cs}
 obstacles=cells(layout['obstacles']);spawns=set().union(*(cells(t['spawns']) for t in layout['teams']));objectives=cells(layout['objectives'])
 assert len(obstacles)==512 and len(spawns)==64 and len(objectives)==16
 assert len(spawns|obstacles|objectives)==592
 assert doc['width']==doc['height']==32 and doc['unitBudget']==64 and doc['durationSteps']==240
 assert doc['width']*doc['height']*doc['unitBudget']*doc['durationSteps']<=16777216
 for team in layout['teams']:
  visited={c:0 for c in cells(team['spawns'])};queue=deque(visited)
  while queue:
   x,y=queue.popleft()
   for nx,ny in [(x-1,y),(x+1,y),(x,y-1),(x,y+1)]:
    if 0<=nx<32 and 0<=ny<32 and (nx,ny) not in obstacles and (nx,ny) not in visited:
     visited[nx,ny]=visited[x,y]+1;queue.append((nx,ny))
  assert objectives<=visited.keys() and spawns<=visited.keys()
  assert min(visited[c] for c in objectives)+3<=240
 assert doc['victory']==dict(combination='ALL',conditions=[dict(metric='CONTROLLED_OBJECTIVES',threshold=1),dict(metric='OBJECTIVE_POINTS',threshold=3)])

def review(kind):
 global HASHES
 before=HASHES;folder=ROOT/kind;result=json.loads((folder/'result.json').read_text())
 assert result['passed'] and result['lifecycle']=='completed' and all(result['checks'].values())
 for name,field in [('runtime-script.mjs','script_sha256'),('server.log','server_log_sha256'),('commands.log','command_log_sha256')]:assert sha((folder/name).read_bytes())==result[field]
 owner,peer,other,reviewer=result['owners'];ops=json.loads((folder/'ops.json').read_text());assert len(ops)==1 and ops[0]['uuid']==reviewer
 assert re.search(r'allow-real-settlement:\s*false',(folder/'config.yml').read_text())
 assert len(result['lifecycles'])==2 and all(l['exit_code']==0 for l in result['lifecycles'])
 stages={};submissions={};pending_records=0
 for name,count in [('baseline-pending',43),('queried-pending',45),('collaborative-pending',45),('awaiting-pending',44),('final-pending',43)]:
  stage={}
  for p in sorted((folder/name).glob('*.submission')):
   s=pending(p.read_bytes());digest=s['doc']['metadata']['hash'];assert p.stem==digest
   if digest in submissions:assert s==submissions[digest]
   submissions[digest]=s;stage[digest]=s;pending_records+=1
  assert len(stage)==count;stages[name]=stage
 public={}
 for p in (folder/'final-published').glob('*/*.json'):
  d=document(p.read_bytes());m=d['metadata'];assert p.parent.name==sha(m['id']['value'].encode()) and p.name==f"{m['version']}-{m['hash']}.json"
  public[m['hash']]=d
 key=json.loads((folder/'fixtures/reviewer.json').read_text());decisions={}
 for p in (folder/'final-decisions').glob('*.decision'):
  digest,outcome=decision(p.read_bytes(),key,submissions);assert p.stem==digest;decisions[digest]=outcome
 assert list(decisions.values()).count('APPROVE')==2 and list(decisions.values()).count('REJECT')==1
 author=json.loads((folder/'fixtures/author.json').read_text())
 large=package((folder/'fixtures/large.sgdesign').read_bytes(),author);connected(large)
 digest=large['metadata']['hash'];assert large==submissions[digest]['doc']==public[digest]
 assert submissions[digest]['fingerprint']==author['keyFingerprint']
 assert len(large['metadata']['permissions']['editors'])==len(large['metadata']['dependencies'])==64
 for dependency in large['metadata']['dependencies']:
  source=public[dependency['hash']];assert dependency==ref(source) and source['metadata']['permissions']['allowClone'] and source['metadata']['permissions']['publicRead']
 raw={};records={}
 for name,meta in result['checkpoints'].items():
  value=(folder/'checkpoints'/f'{name}.state').read_bytes();assert sha(value)==meta['sha256'];raw[name]=value
  records[name]=record(value,meta['owner'])
 own=records['owner-submitted']['persisted'];collaborative=records['collaborator-submitted']['persisted']
 assert own['metadata']['author']==collaborative['metadata']['author']==owner
 assert submissions[own['metadata']['hash']]['submitter']==owner and submissions[collaborative['metadata']['hash']]['submitter']==peer
 assert decisions[own['metadata']['hash']]=='APPROVE' and decisions[collaborative['metadata']['hash']]=='REJECT'
 assert collaborative['metadata']['hash'] not in public
 expected_rows=rows(large);assert len(expected_rows)==735
 detail_count=list_count=read_only=0
 for label,q in result['queries'].items():
  if q['before'] is not None:assert q['before']==q['after'];read_only+=1
  if 'hashes' in q:
   stage=stages['final-pending' if label=='final-list' else 'awaiting-pending' if label=='restarted-list' else 'queried-pending']
   ordered=sorted(stage,key=lambda h:(stage[h]['timestamp'],h));command=q['suffix'].split();page=int(command[2]) if len(command)>2 else 1
   selected=ordered[(page-1)*20:page*20];assert q['hashes']==selected
   assert q['lines'][0]==f"待审核竞技规则集 | records={len(ordered)} | page={page}/{(len(ordered)+19)//20}"
   actual=[line for line in q['lines'] if re.match('[0-9a-f]{64} \\| ',line)]
   expected=[]
   for h in selected:
    s=stage[h];m=s['doc']['metadata'];suffix='Ed25519='+s['fingerprint'] if s['fingerprint'] else 'unsigned'
    expected+=[f"{h} | {m['id']['value']}@{m['version']} | author={m['author']} | submitter={s['submitter']} | {suffix} [详情]"]
   assert actual==expected;list_count+=len(selected)
  if 'detail_rows' in q:
   command=q['suffix'].split();h=command[2];page=int(command[3]);d=submissions[h]['doc'];all_rows=rows(d)
   selected=all_rows[(page-1)*20:page*20];actual=q['lines'][3:3+len(selected)]
   if 'source_wire' in q:
    source=source_wire(q['source_wire']);at=next(i for i,line in enumerate(actual) if line.startswith('source='));actual[at]=source
   assert q['detail_rows']==selected==actual
   m=d['metadata'];assert q['lines'][0]==f"Arena review candidate | {h} | {m['id']['value']}@{m['version']} | rows={len(all_rows)} | page={page}/{(len(all_rows)+19)//20}"
   assert q['lines'][1].startswith(f"author={m['author']} | submitter={submissions[h]['submitter']} | submitted=")
   decision_state='APPROVE' if label in ['awaiting-approval','restarted-awaiting'] else 'NONE'
   fingerprint=submissions[h]['fingerprint'] or 'unsigned-submission'
   assert q['lines'][2]==f'author-key={fingerprint} | decision={decision_state}'
   detail_count+=len(selected)
  if label.startswith('denied-'):assert len(q['lines'])==1 and 'permission denied' in q['lines'][0]
 assert [row for i in range(1,38) for row in result['queries'][f'large-{i}']['detail_rows']]==expected_rows
 assert result['queries']['awaiting-approval']['before']['arena-reviews/decisions/'+digest+'.decision']['sha256']==sha((folder/'final-decisions'/f'{digest}.decision').read_bytes())
 assert all(digest not in name for name in result['queries']['awaiting-approval']['after'] if name.startswith('published-designs/'))
 assert result['queries']['restarted-awaiting']['detail_rows']==result['queries']['large-37']['detail_rows']
 report=dict(consistent=True,pending_envelopes=pending_records,unique_candidates=len(submissions),canonical_design_hashes=HASHES-before,
  player_checkpoints=len(raw),author_packages=1,signed_decisions=len(decisions),read_only_snapshots=read_only,
  candidate_detail_rows=detail_count,pending_list_rows=list_count,large_map_rows=len(expected_rows),large_map_pages=37,
  exact_provenance_and_controls=True,decision_and_publication_separated=True,all_large_map_coordinates_and_dependencies=True)
 (folder/'independent-review.json').write_text(json.dumps(report,indent=2)+'\n')
 return report,raw,public,{k:v['doc'] for k,v in submissions.items()}
if __name__=='__main__':
 reviews={kind:review(kind) for kind in ['paper','folia']}
 assert reviews['paper'][1:]==reviews['folia'][1:]
 summary=dict(consistent=True,corresponding_checkpoints_candidates_and_releases_identical=True,servers={k:v[0] for k,v in reviews.items()})
 (ROOT/'independent-review.json').write_text(json.dumps(summary,indent=2)+'\n');print(json.dumps(summary))
