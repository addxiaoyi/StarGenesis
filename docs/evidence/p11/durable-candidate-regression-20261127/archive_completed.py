"""Freeze the original candidate's completed integration regression, excluding local keys and worlds."""
from pathlib import Path
import hashlib,json,re,shutil,time
ROOT=Path(__file__).resolve().parents[2];WORK=Path(__file__).resolve().parent
DEST=ROOT/'docs/evidence/p11/durable-candidate-regression-20261127';MANIFEST=DEST.with_suffix('.json')
assert not DEST.exists() and not MANIFEST.exists()
plan=json.loads((WORK/'plan.json').read_text());state=json.loads((WORK/'pending-reviews.json').read_text())
assert state['passed'] and not state['pending']
pids={};secrets=set()
def processes(value,label):
 if isinstance(value,dict):
  for key,item in value.items():
   if key in ['pid','worker_pid','coordinator_pid','process_pid','server_pid','jvm_pid'] and type(item) is int and item>0:
    pids.setdefault(item,set()).add(label)
   else:processes(item,label)
 elif isinstance(value,list):
  for item in value:processes(item,label)
for name,command in plan['tasks'].items():
 worker=json.loads((WORK/(name+'-worker.json')).read_text());raw=json.loads((WORK/(name+'.json')).read_text())
 assert worker['exit_code']==0 and worker['command']==command and raw['passed']
 processes(worker,name+':worker')
 for field in ['servers','intentional_restarts','lifecycles','restarts','members','probes','probe','cluster_cleanup']:
  if field in raw:processes(raw[field],name+':'+field)
 if name.startswith(('protocol-','factory-','cluster-')):
  config=(WORK/name/'hub_a/plugins/StarGenesis/config.yml').read_text()
  found=re.findall(r'^    hub_b: "([A-Za-z0-9+/=]+)"$',config,re.M);assert len(found)==1
  secrets.add(found[0].encode())
observed={'observed_at':time.time(),'processes':[{'pid':pid,'sources':sorted(labels),'present_at_observation':Path('/proc',str(pid)).exists()} for pid,labels in sorted(pids.items())]}
assert all(not r['present_at_observation'] for r in observed['processes'])
(WORK/'owned-processes.json').write_text(json.dumps(observed,indent=2)+'\n')
def copy(path):
 relative=path.relative_to(WORK);assert not path.is_symlink()
 data=path.read_bytes()
 assert not any(secret in data for secret in secrets),'Local proxy key appears in '+str(relative)
 assert not re.search(rb'-----BEGIN (?:RSA |EC |ENCRYPTED )?PRIVATE KEY-----\r?\n[A-Za-z0-9+/=\r\n]+-----END ',data),relative
 assert path.suffix not in ['.jar','.class','.p12','.pem'],relative
 target=DEST/relative;target.parent.mkdir(parents=True,exist_ok=True);shutil.copy2(path,target)
for tree in ['source','review']:
 for path in sorted((WORK/tree).rglob('*')):
  if path.is_file():copy(path)
for pattern in ['*.json','*.log','*.py']:
 for path in sorted(WORK.glob(pattern)):
  if path.name=='finalization.json' or path.name.startswith('finalize-') or path.name=='finalization-worker.log':continue
  copy(path)
record={'source_commit':plan['source_commit'],'archive_directory':DEST.name,'created_at':time.time(),
 'plugins':{'21':plan['plugin_sha256'],'25':plan['plugin_java25_sha256']},
 'scope':'22 integration regressions on the original 517c602 durable storage candidate. Later settlement async commands use a separate artifact and evidence. Frozen builds and settlement faults are referenced, not rerun. Shared host, synthetic clients and providers; no real economic effects, independent organization identity, physical power loss, human or target-hardware acceptance.',
 'local_authentication':'Proxy HMACs were independently checked using local-only test keys. Those keys are excluded; portable auditing checks packet structure, state, hashes and preserved local verification records.',
 'files':{str(p.relative_to(DEST)):hashlib.sha256(p.read_bytes()).hexdigest() for p in sorted(DEST.rglob('*')) if p.is_file()}}
record['file_count']=len(record['files']);MANIFEST.write_text(json.dumps(record,indent=2)+'\n')
print(json.dumps({'manifest':str(MANIFEST),'files':record['file_count'],'observed_exited_pids':len(pids)}))
