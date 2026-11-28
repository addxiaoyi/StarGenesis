from pathlib import Path
import datetime,hashlib,json,shutil,subprocess,sys,tarfile,zipfile
repo=Path.cwd();work=Path(__file__).resolve().parent
dest=repo/'docs/evidence/p4/protocol-mailbox-20261128';dest.mkdir(parents=True)
def sha(path):return hashlib.sha256(path.read_bytes()).hexdigest()
def copy(path,name):
 target=dest/name;target.parent.mkdir(parents=True,exist_ok=True);shutil.copyfile(path,target)
for path in sorted(work.iterdir()):
 if path.is_file() and path.name not in {'archive-result.json','audit-result.json'} and path.suffix in {'.py','.json','.log','.stderr'}:copy(path,path.name)
for dirname in ['baseline','focused','inputs','trace-old','trace-new','trace-new25']:
 for path in (work/dirname).iterdir():
  if path.is_file() and path.suffix!='.jar':copy(path,dirname+'/'+path.name)
for java in ['java21','java25']:
 for filename in ['verify.log','reports.tar.gz','build.json']:copy(work/java/filename,java+'/'+filename)
 for label,path in [('old',repo/'.work/ecology-editing-20261128'/java/'plugin.jar'),('new',work/java/'plugin.jar')]:
  with zipfile.ZipFile(path) as jar:
   target=dest/java/(label+'-ProtocolMailboxHub.class');target.write_bytes(jar.read('dev/stargenesis/sim/ProtocolMailboxHub.class'))
sources=['scripts/fixtures/ProtocolMailboxProbe.java','scripts/protocol_chip_menu_smoke.mjs','scripts/server_benchmark.mjs','scripts/protocol_proxy_smoke_helpers.mjs','scripts/check_boundaries.py','stargenesis-api/src/main/java/dev/stargenesis/api/sim/AgentId.java']
for name in ['ProtocolMailboxHub','ProtocolMailboxCheckpoint','ProtocolMailboxCheckpointCodec','ProtocolMessage','ProtocolDelivery','OwnerThread']:
 sources.append('stargenesis-sim/src/main/java/dev/stargenesis/sim/'+name+'.java')
for name in ['ProtocolMailboxLifecycleTest','ProtocolMailboxHubTest','ProtocolMailboxCheckpointCodecTest']:
 sources.append('stargenesis-sim/src/test/java/dev/stargenesis/sim/'+name+'.java')
for name in ['ProtocolNetworkService','ProtocolInboxCheckpointCodec','ProtocolInboxCheckpoint','ProtocolChipStateCodec','ProtocolChipState','PlayerStateFileStore']:
 sources.append('stargenesis-paper/src/main/java/dev/stargenesis/paper/'+name+'.java')
for name in sources:copy(repo/name,'source/'+name)
pids=set()
for path in [work/'build-commands.json',work/'auxiliary-commands.json',work/'probe-commands.json',work/'runtime-commands.json']:
 for record in json.loads(path.read_text()):
  assert record['exit_code']==0; pids.add(record['pid'])
for folder,exit_code in [('baseline',1),('focused',0)]:
 path=work/folder/('regression-command.json' if folder=='baseline' else 'command.json')
 record=json.loads(path.read_text());assert record['exit_code']==exit_code;pids.add(record['pid'])
runtime=[]
for kind in ['paper','folia']:
 result=json.loads((work/(kind+'-runtime.json')).read_text());assert result['passed'] and result['lifecycle']=='completed' and not result.get('cleanup_error')
 assert all(result['checks'].values())
 assert result['plugin_sha256']==sha(work/'java21/plugin.jar')
 assert result['script_sha256']==sha(repo/'scripts/protocol_chip_menu_smoke.mjs')
 directory=work/('runtime-'+kind)
 copy(work/(kind+'-runtime.json'),kind+'/result.json')
 for filename in ['commands.log','server.log','ops.json']:copy(directory/filename,kind+'/'+filename)
 copy(directory/'plugins/StarGenesis/config.yml',kind+'/config.yml')
 for path in (directory/'checkpoints').glob('*.state'):copy(path,kind+'/checkpoints/'+path.name)
 for life in result['lifecycles']:
  assert life['exit_code']==0 or life['signal']=='SIGKILL';pids.add(life['pid'])
 runtime.append({'kind':kind,'checks':len(result['checks']),'lifecycles':len(result['lifecycles'])})
with (dest/'independent-runtime.json').open('w') as out:
 subprocess.run([sys.executable,'-B',str(dest/'review_chips.py'),str(dest)],stdout=out,check=True)
assert not [pid for pid in pids if Path('/proc/'+str(pid)).exists()]
summary={'phase':'P4 mailbox recovery boundaries and batch cleanup','created_utc':datetime.datetime.now(datetime.timezone.utc).isoformat(),'base_commit':subprocess.check_output(['git','rev-parse','HEAD'],text=True).strip(),
 'new_java_tests':7,'initial_baseline_tests':6,'initial_baseline_failures':2,'focused_tests':19,
 'builds':{java:json.loads((work/java/'build.json').read_text()) for java in ['java21','java25']},
 'jar_comparison':json.loads((work/'jar-comparison.json').read_text()),'python_tests':32,'module_boundaries':'passed','runtime':runtime,
 'mailbox_audit':json.loads((dest/'independent-mailboxes.json').read_text()),'runtime_audit':json.loads((dest/'independent-runtime.json').read_text()),
 'measurements':json.loads((work/'measurement.json').read_text()),
 'changes':['Reject cumulative permissions above 64 before mutating registration.','Reject full queues before allocating a new recipient mailbox.','Validate complete acknowledgements before bulk removal; drain entire mailboxes and compact expired queues without per-message searches.'],
 'compatibility':'Only ProtocolMailboxHub.class changes in each plugin; checkpoint and wire formats, deterministic ordering and rejected-send accounting remain unchanged.',
 'limitations':['Synthetic 4096-message restored queues on a shared host; preparation excluded from timed and allocation intervals; no disk, network or target-hardware performance acceptance.','Two offline clients per runtime; one owned JVM SIGKILL and two normal exits per server; no real-player or physical power-loss acceptance.','No new proxy, cluster, full Node suite or long-duration load matrix; real settlement remains disabled; external phase gates remain open.'],
 'cleanup':{'observed_pids':sorted(pids),'all_observed_processes_exited':True}}
summary['files']=[{'path':str(path.relative_to(repo)),'sha256':sha(path),'bytes':path.stat().st_size} for path in sorted(dest.rglob('*')) if path.is_file()]
manifest=dest.with_suffix('.json');manifest.write_text(json.dumps(summary,ensure_ascii=False,indent=2)+'\n')
print(json.dumps({'files':len(summary['files']),'recorded_processes':len(pids),'runtime':runtime,'manifest_sha256':sha(manifest)},indent=2))
