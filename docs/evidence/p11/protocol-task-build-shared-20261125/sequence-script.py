import datetime,hashlib,json,os,pathlib,socket,subprocess,time
root=pathlib.Path('/home/add/stargenesis')
state_path=root/'.work/p11-protocol-tasks-sequence-20261125.json'
assert not state_path.exists()
plugin=root/'.work/p11-protocol-tasks-java21.jar'
expected='eccf5e615a6f2a1a0289a1dfd985f058b96a05d396119a401c44b4a5ce70bc19'
assert hashlib.sha256(plugin.read_bytes()).hexdigest()==expected
predecessor=root/'.work/p11-ledger-names-sequence-20261125.json'
frozen_tools={'/home/add/stargenesis/.work/p11-protocol-tasks-tools/archive_benchmarks.py': 'a315063d3b0dcd056ecc996df1d6065df5d64c25b7e1377565144ef673bf4c2e', '/home/add/stargenesis/.work/p11-protocol-tasks-tools/audit_benchmark_evidence.py': '1509a5509542943e538767046d46bb2898b176d3f2158c49af10dca5f4cf3e86', '/home/add/stargenesis/.work/p11-protocol-tasks-tools/server_benchmark.mjs': '61319f02ef7752b496bc53109e6d522cf146bc55b474748dc539afbcec1a2f92'}
def verify_tools():
 for file,digest in frozen_tools.items():assert hashlib.sha256(pathlib.Path(file).read_bytes()).hexdigest()==digest,file
verify_tools()
prerequisite_path=root/'docs/evidence/p4/task-queues-20261125.json'
prerequisite=json.loads(prerequisite_path.read_text())
assert prerequisite['plugin_sha256']==expected and len(prerequisite['runtime'])==6
assert all(record['passed'] for record in prerequisite['runtime'])
for name,digest in prerequisite['files'].items():
 assert hashlib.sha256((prerequisite_path.with_suffix('')/name).read_bytes()).hexdigest()==digest,name
prerequisite_runtime=json.loads((root/'.work/protocol-tasks-runtime-sequence-20261125.json').read_text())
assert prerequisite_runtime['lifecycle']=='completed' and prerequisite_runtime['passed']
assert not pathlib.Path('/proc',str(prerequisite_runtime['worker_pid'])).exists()
state={'lifecycle':'waiting','worker_pid':os.getpid(),'plugin_sha256':expected,'profiles':[],
 'scope':'Current bounded protocol task queue build, sequentially after the frozen ledger-name queue. Shared local host; unrelated Minecraft services are retained. Four offline factory clients and 72000 simulated ticks per profile. Isolated and target-hardware acceptance remains deferred by the user. Other development JVMs may overlap and are recorded by the harness. No real settlement.',
 'started_at':datetime.datetime.now(datetime.timezone.utc).isoformat(), 'waiting_for':str(predecessor), 'frozen_tools':frozen_tools}
state['prerequisite_runtime_evidence']={'path':str(prerequisite_path.relative_to(root)),'sha256':hashlib.sha256(prerequisite_path.read_bytes()).hexdigest(),'implementation_commit':prerequisite['implementation_commit']}
def save():
 p=state_path.with_suffix('.tmp');p.write_text(json.dumps(state,indent=2)+'\n');p.replace(state_path)
save()
try:
 previous=json.loads(predecessor.read_text())
 previous_pid=previous['worker_pid']
 previous_proc=pathlib.Path('/proc',str(previous_pid))
 previous_start=(previous_proc/'stat').read_text().split(') ',1)[1].split()[19] if previous_proc.exists() else None
 state['predecessor_worker_pid']=previous_pid;state['predecessor_start_ticks']=previous_start;save()
 while True:
  previous=json.loads(predecessor.read_text())
  assert previous['worker_pid']==previous_pid and previous['plugin_sha256']=='b535b3985e64a96ff75248a0815d853d2edd03bd24c3bfddbcdf0912cbfc22a4'
  alive=previous_proc.exists()
  if alive:
   assert (previous_proc/'stat').read_text().split(') ',1)[1].split()[19]==previous_start, 'Predecessor PID identity changed'
  if previous['lifecycle']=='failed':raise RuntimeError('Predecessor failed; inspect it before running more benchmarks')
  if not alive:
   assert previous['lifecycle']=='completed' and previous.get('portable_audits_consistent'), 'Predecessor stopped without complete evidence'
   assert (root/previous['evidence']).is_file()
   break
  time.sleep(10)
 previous_manifest=root/previous['evidence']
 previous_archive=json.loads(previous_manifest.read_text())
 assert previous_archive['plugin_sha256']==previous['plugin_sha256']
 assert previous_archive.get('supplemental_completion_review')=='completion-review.json'
 for file in previous_archive['files']:
  assert hashlib.sha256((root/file['path']).read_bytes()).hexdigest()==file['sha256'],file['path']
 state['predecessor_evidence']={'path':str(previous_manifest.relative_to(root)),'sha256':hashlib.sha256(previous_manifest.read_bytes()).hexdigest()}
 assert hashlib.sha256(plugin.read_bytes()).hexdigest()==expected
 state['lifecycle']='running';state['measurement_queue_started_at']=datetime.datetime.now(datetime.timezone.utc).isoformat();save()
 for kind,profile in [('paper','default'),('folia','default'),('paper','reserve20'),('folia','reserve20')]:
  verify_tools()
  assert hashlib.sha256(plugin.read_bytes()).hexdigest()==expected
  prefix=f'p11-protocol-tasks-{kind}-{profile}-20261125';raw=root/f'.work/{prefix}.json'
  assert not raw.exists()
  with socket.socket() as sock:sock.bind(('127.0.0.1',0));port=sock.getsockname()[1]
  command=['node','/home/add/stargenesis/.work/p11-protocol-tasks-tools/server_benchmark.mjs','--kind',kind,'--java','/usr/lib/jvm/java-21-openjdk-amd64/bin/java',
   '--server-jar',f'/home/add/StarGenesis/.work/server-artifacts/{kind}-1.21.11-{132 if kind=="paper" else 14}.jar',
   '--plugin-jar',str(plugin),'--runtime-directory',f'/home/add/StarGenesis/.work/workshop-final-console-{kind}',
   '--directory',str(root/f'.work/{prefix}'),'--result',str(raw),'--port',str(port),'--accept-eula',
   '--duration-seconds','1800','--allow-concurrent-java','--gc-log','--environment-note',state['scope']]
  if profile=='reserve20':command+=['--g1-reserve-percent','20']
  record={'kind':kind,'profile':profile,'command':command,'result':str(raw),'started_at':datetime.datetime.now(datetime.timezone.utc).isoformat()}
  state['profiles'].append(record);save()
  with (root/f'.work/{prefix}-launch.log').open('x') as log:
   process=subprocess.Popen(command,cwd=root,stdout=log,stderr=subprocess.STDOUT)
   record['worker_pid']=process.pid;save();record['exit_code']=process.wait()
  data=json.loads(raw.read_text());assert data['lifecycle']=='completed'
  pid=data.get('server_process',{}).get('pid');assert not pid or not pathlib.Path(f'/proc/{pid}').exists()
  record['passed']=data['passed'];record['completed_at']=datetime.datetime.now(datetime.timezone.utc).isoformat();save()
 state['lifecycle']='completed';state['completed_at']=datetime.datetime.now(datetime.timezone.utc).isoformat();save()
 verify_tools()
 out='docs/evidence/p11/protocol-task-build-shared-20261125'
 with (root/'.work/p11-protocol-tasks-final-audit-20261125.log').open('x') as log:
  audit=subprocess.run(['python3','/home/add/stargenesis/.work/p11-protocol-tasks-tools/archive_benchmarks.py','--sequence',str(state_path),'--output',out],cwd=root,stdout=log,stderr=subprocess.STDOUT)
 state['audit_exit_code']=audit.returncode;save()
 if audit.returncode:raise RuntimeError('Benchmark archiver failed; retain raw evidence and inspect audit log')
 for record in state['profiles']:
  prefix=f'{record["kind"]}-{record["profile"]}'
  command=['python3','/home/add/stargenesis/.work/p11-protocol-tasks-tools/audit_benchmark_evidence.py','--result',f'{out}/{prefix}.json','--gc-log',f'{out}/{prefix}-gc.log',
   '--expected-plugin-sha256',expected,'--output',f'{out}/{prefix}-portable-audit.json']
  audit=subprocess.run(command,cwd=root,capture_output=True,text=True)
  if audit.returncode:raise RuntimeError('Portable audit failed: '+audit.stderr+audit.stdout)
 archive=root/out;manifest=archive.with_suffix('.json');report=json.loads(manifest.read_text())
 import shutil
 shutil.copy2(__file__,archive/'sequence-script.py')
 shutil.copy2('/home/add/stargenesis/.work/p11-protocol-tasks-tools/audit_benchmark_evidence.py',archive/'portable-auditor.py')
 report['files']=[{'path':str(p.relative_to(root)),'sha256':hashlib.sha256(p.read_bytes()).hexdigest(),'bytes':p.stat().st_size} for p in sorted(archive.iterdir()) if p.is_file()]
 manifest.write_text(json.dumps(report,indent=2)+'\n')
 state['evidence']=str(manifest.relative_to(root));state['portable_audits_consistent']=True;save()
except BaseException as error:
 state['lifecycle']='failed';state['error']=repr(error);save();raise
