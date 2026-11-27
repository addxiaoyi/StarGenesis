"""Freeze completed async command evidence and all raw prior-candidate latency samples."""
from pathlib import Path
import hashlib,json,re,shutil,time
ROOT=Path(__file__).resolve().parents[2];WORK=Path(__file__).resolve().parent
DEST=ROOT/'docs/evidence/p9/settlement-async-20261127';MANIFEST=DEST.with_suffix('.json')
assert not DEST.exists() and not MANIFEST.exists()
plan=json.loads((WORK/'plan.json').read_text());pids={}
for version in ['21','25']:
 node=(WORK/('node-java'+version+'.log')).read_text()
 assert re.search(r'^# pass 135$',node,re.M) and re.search(r'^# fail 0$',node,re.M)
 for line in node.splitlines():
  if line.startswith('# {"validatorFailure":'):
   event=json.loads(line[2:])
   for row in event['events']:
    if row.get('pid'):pids.setdefault(row['pid'],set()).add('node-java'+version+':validator')
for name in plan['tasks']:
 worker=json.loads((WORK/(name+'-worker.json')).read_text());assert worker['exit_code']==0
 for field in ['coordinator_pid','worker_pid']:pids.setdefault(worker[field],set()).add(name+':'+field)
 raw=json.loads((WORK/'review'/name/'result.json').read_text());assert raw['passed']
 for row in raw['lifecycles']:
  assert row['exit_code']==0 and row['signal'] is None
  pids.setdefault(row['pid'],set()).add(name+':server')
observed={'observed_at':time.time(),'processes':[{'pid':p,'sources':sorted(s),'present_at_observation':Path('/proc',str(p)).exists()} for p,s in sorted(pids.items())]}
assert all(not p['present_at_observation'] for p in observed['processes'])
(WORK/'owned-processes.json').write_text(json.dumps(observed,indent=2)+'\n')
def copy(path):
 target=DEST/path.relative_to(WORK);target.parent.mkdir(parents=True,exist_ok=True);shutil.copy2(path,target)
for version in ['21','25']:
 for path in (WORK/('java'+version)).rglob('*'):
  if path.is_file() and path.suffix in ['.json','.xml']:copy(path)
for tree in ['source','review','previous','latency']:
 for path in (WORK/tree).rglob('*'):
  if path.is_file():copy(path)
for pattern in ['*.json','*.log','*.py']:
 for path in WORK.glob(pattern):copy(path)
for path in DEST.rglob('*'):
 if path.is_file():
  assert path.suffix not in ['.jar','.class','.pem','.p12','.key']
  assert not re.search(rb'-----BEGIN (?:RSA |EC |ENCRYPTED )?PRIVATE KEY-----\r?\n[A-Za-z0-9+/=\r\n]+-----END ',path.read_bytes())
record={'source_commit':plan['source_commit'],'tool_commit':plan['tool_commit'],'archive_directory':DEST.name,
 'created_at':time.time(),'plugins':{v:json.loads((WORK/('java'+v)/'build.json').read_text())['plugin_sha256'] for v in ['21','25']},
 'scope':'Settlement command storage worker, authorization/identity checks, commit admission and shutdown. Dual-JDK builds and Java 21 Paper/Folia synthetic receipt recovery. The included latency diagnostic belongs to the previous 35b7d4 candidate and is a shared-host warm-cache diagnostic; it is not a current-candidate performance or target-hardware certification. No real settlement, actual economic effects, Java 25 Minecraft, organizational identity, physical power-loss or human acceptance.',
 'notes':['Existing syscall durability and broad candidate regression are not rerun or claimed for this artifact.',
 'The recovery SDK is unchanged; 29 packaged SDK classes match their plugin classes on each JDK.',
 'Every original diagnostic sample and persisted synthetic fixture is retained, including warmups and outliers.',
 'A timeout cannot interrupt a running provider callback; its late result cannot admit a commit.'],
 'files':{str(p.relative_to(DEST)):hashlib.sha256(p.read_bytes()).hexdigest() for p in sorted(DEST.rglob('*')) if p.is_file()}}
record['file_count']=len(record['files']);MANIFEST.write_text(json.dumps(record,ensure_ascii=False,indent=2)+'\n')
print(json.dumps({'manifest':str(MANIFEST),'files':record['file_count'],'observed_exited_pids':len(pids)}))
