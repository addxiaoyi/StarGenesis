"""Recompute the frozen durable candidate's 22 integration regressions from portable evidence."""
import hashlib,json,re,subprocess,sys
from pathlib import Path
sys.dont_write_bytecode=True

def sha(path):return hashlib.sha256(path.read_bytes()).hexdigest()
def compute(group,code,*args):
 command=['python3','-B','-c','import json,sys;from pathlib import Path;sys.path.insert(0,sys.argv[1]);'+code,str(group),*map(str,args)]
 output=subprocess.run(command,cwd='/',text=True,capture_output=True)
 assert output.returncode==0,(str(group),output.stderr)
 return json.loads(output.stdout)
def without_hmac(value):
 if isinstance(value,dict):return {k:without_hmac(v) for k,v in value.items() if not k.startswith('hmac_verified')}
 if isinstance(value,list):return [without_hmac(v) for v in value]
 return value

def audit(manifest):
 assert __debug__
 manifest=Path(manifest).resolve();record=json.loads(manifest.read_text());root=manifest.parent/record['archive_directory']
 assert root.is_dir() and root.resolve().is_relative_to(manifest.parent)
 assert record['source_commit'].startswith('517c602')
 actual={str(p.relative_to(root)) for p in root.rglob('*') if p.is_file()}
 assert actual==set(record['files']) and len(actual)==record['file_count']
 for name,digest in record['files'].items():
  path=root/name;assert path.resolve().is_relative_to(root) and not path.is_symlink()
  assert sha(path)==digest,name
 plan=json.loads((root/'plan.json').read_text());artifact=json.loads((root/'artifact-reference.json').read_text())
 assert plan['source_commit']==record['source_commit']
 assert record['plugins']=={'21':plan['plugin_sha256'],'25':plan['plugin_java25_sha256']}
 for v in ['21','25']:
  assert artifact['artifacts']['plugin-java'+v+'.jar']==record['plugins'][v]==artifact['builds'][v]['plugin_sha256']
  assert artifact['artifacts']['sdk-java'+v+'.jar']==artifact['builds'][v]['sdk_sha256']
 for name,digest in plan['sources'].items():assert record['files']['source/'+name]==digest
 source=json.loads((root/'production-source-reference.json').read_text());assert source['commit']==record['source_commit']
 assert len(source['files'])==353
 for name,digest in source['files'].items():assert record['files']['source/'+name]==digest
 expected_counts={'player':59,'protocol':77,'factory':77,'cluster':41,'room':68,'ecology':76,'sdk':117,'review':140,'archive':36}
 expected={'etcd-'+case+'-java'+v for case in ['store','read'] for v in ['21','25']}
 expected|={mode+'-'+kind+'-01' for mode in expected_counts for kind in ['paper','folia']}
 assert set(plan['tasks'])==expected and len(expected)==22
 reports={};total=0
 for name in sorted(expected):
  worker=json.loads((root/(name+'-worker.json')).read_text());assert worker['exit_code']==0 and worker['finished_at']
  assert worker['command']==plan['tasks'][name]
  assert worker['script_sha256']==plan['sources'][worker['command'][1]]
  mode=name.split('-')[0]
  if mode in ['etcd','player']:group=root/'review/recovery';folder=group/(name.split('-')[1] if mode=='player' else name)
  elif mode in ['protocol','factory','cluster']:group=root/'review/proxy';folder=group/name
  elif mode=='room':group=root/'review/room';folder=group/name
  elif mode in ['ecology','sdk']:group=root/'review/services';folder=group/name
  else:group=root/'review/design';folder=group/name
  raw=json.loads((folder/'result.json').read_text());assert raw['passed'] and not raw.get('error') and not raw.get('cleanup_error')
  expected_count=(16 if '-store-' in name else 7) if mode=='etcd' else expected_counts[mode]
  assert len(raw['checks'])==expected_count and all(v is True for v in raw['checks'].values());total+=expected_count
  version='25' if name.endswith('25') else '21';field='plugin_jar_sha256' if mode in ['protocol','factory','cluster'] else 'plugin_sha256'
  assert raw[field]==record['plugins'][version]
  if 'script_sha256' in raw:assert raw['script_sha256']==worker['script_sha256']
  if 'benchmark_script_sha256' in raw:
   assert raw['benchmark_script_sha256']==plan['sources']['scripts/protocol_proxy_smoke.mjs']
  if mode=='etcd':
   case=name.split('-')[1]
   report=compute(group,'import review_etcd;print(json.dumps(review_etcd.review_'+case+'(Path(sys.argv[2]))))',folder)
   assert report==json.loads((folder/'independent-review.json').read_text())
  elif mode=='player':
   assert raw['legacy_plugin_sha256']==artifact['artifacts']['legacy.jar']
   for file,field in [('server.log','server_log_sha256'),('commands.log','command_log_sha256')]:assert sha(folder/file)==raw[field]
   report=compute(group,'import review_candidate;report,raw,values=review_candidate.review_player(sys.argv[2],write=False);print(json.dumps(report))',name.split('-')[1])
   assert report==json.loads((folder/'independent-review.json').read_text())
  elif mode in ['protocol','factory','cluster']:
   report=compute(group,'import review_run;print(json.dumps(review_run.review(Path(sys.argv[2]))))',folder)
   local=json.loads((root/(name+'-independent-review.json')).read_text())
   assert local['hmac_verified_locally'] is True and report['hmac_verified_locally'] is False
   assert without_hmac(report)==without_hmac(local)
  elif mode=='room':
   report=compute(group,'import review_room_run;print(json.dumps(review_room_run.review(Path(sys.argv[2]))))',folder)
   assert report==json.loads((root/(name+'-independent-review.json')).read_text())
  elif mode in ['ecology','sdk']:
   report=compute(group,'import review_run;print(json.dumps(review_run.review(Path(sys.argv[2]),sys.argv[3])))',folder,mode)
   assert report==json.loads((root/(name+'-independent-review.json')).read_text())
  else:
   report=compute(group,'import audit_runtime;print(json.dumps(audit_runtime.audit(Path(sys.argv[2]))))',folder)
   assert report==json.loads((root/(name+'-independent-review.json')).read_text())
  reports[name]=report
 assert reports['etcd-store-java21']['normalized_snapshots']==reports['etcd-store-java25']['normalized_snapshots']
 matching=0
 for path in (root/'review/recovery/paper/checkpoints').glob('*.state'):
  if path.name.endswith('protocol-inbox.state'):continue
  assert path.read_bytes()==(root/'review/recovery/folia/checkpoints'/path.name).read_bytes();matching+=1
 assert matching==22
 observed=json.loads((root/'owned-processes.json').read_text())
 assert observed['processes'] and all(not p['present_at_observation'] for p in observed['processes'])
 return {'passed':True,'files':len(actual),'runs':22,'checks':total,'matching_personal_checkpoint_pairs':matching,
  'player_checkpoints':50,'etcd_snapshots':8,
  'proxy_snapshot_files':sum(r['snapshot_count'] for n,r in reports.items() if n.startswith(('protocol-','factory-','cluster-'))),
  'locally_authenticated_packets':sum(r['packet_count'] for n,r in reports.items() if n.startswith(('protocol-','factory-','cluster-'))),
  'observed_exited_pids':len(observed['processes']),
  'scope':'Exact 517c602 artifacts; no claim for later async command artifact. HMACs were independently checked against local-only keys before archival; portable audit verifies packet structure, hashes and retained local verdicts without those keys. Synthetic clients/providers, no real settlement, human, target-hardware or physical power-loss acceptance.'}
if __name__=='__main__':print(json.dumps(audit(sys.argv[1]),ensure_ascii=False,indent=2))
