import datetime,hashlib,json,os,pathlib,socket,subprocess
root=pathlib.Path('/home/add/stargenesis')
state_path=root/'.work/p11-recovery-sequence-20261125.json'
assert not state_path.exists()
plugin=root/'.work/p9-recovery-v3-java21.jar'
expected='7fb11563d7a38cb42828380fd362d2249968b6c4a39611a31f5f01035b37cec8'
assert hashlib.sha256(plugin.read_bytes()).hexdigest()==expected
for previous in ['final-validation-sequence-20261125.json','p9-recovery-runtime3-sequence-20261125.json']:
 data=json.loads((root/'.work'/previous).read_text());assert data['lifecycle']=='completed' and data['passed']
 assert not pathlib.Path(f'/proc/{data["worker_pid"]}').exists()
state={'lifecycle':'running','worker_pid':os.getpid(),'plugin_sha256':expected,'profiles':[],
 'scope':'Shared local host; unrelated Minecraft services are retained. Isolated and target-hardware acceptance remains deferred by the user. Future development JVMs may overlap and will be recorded by the harness.',
 'started_at':datetime.datetime.now(datetime.timezone.utc).isoformat()}
def save():
 p=state_path.with_suffix('.tmp');p.write_text(json.dumps(state,indent=2)+'\n');p.replace(state_path)
save()
try:
 for kind,profile in [('paper','default'),('folia','default'),('paper','reserve20'),('folia','reserve20')]:
  assert hashlib.sha256(plugin.read_bytes()).hexdigest()==expected
  prefix=f'p11-recovery-{kind}-{profile}-20261125';raw=root/f'.work/{prefix}.json'
  assert not raw.exists()
  with socket.socket() as sock:sock.bind(('127.0.0.1',0));port=sock.getsockname()[1]
  command=['node','scripts/server_benchmark.mjs','--kind',kind,'--java','/usr/lib/jvm/java-21-openjdk-amd64/bin/java',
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
 out='docs/evidence/p11/recovery-build-shared-20261125'
 with (root/'.work/p11-recovery-final-audit-20261125.log').open('x') as log:
  audit=subprocess.run(['python3','.work/audit_current_benchmarks.py','--sequence',str(state_path),'--output',out],cwd=root,stdout=log,stderr=subprocess.STDOUT)
 state['audit_exit_code']=audit.returncode;save()
 if audit.returncode:raise RuntimeError('Benchmark archiver failed; retain raw evidence and inspect audit log')
 for record in state['profiles']:
  prefix=f'{record["kind"]}-{record["profile"]}'
  command=['python3','scripts/audit_benchmark_evidence.py','--result',f'{out}/{prefix}.json','--gc-log',f'{out}/{prefix}-gc.log',
   '--expected-plugin-sha256',expected,'--output',f'{out}/{prefix}-portable-audit.json']
  audit=subprocess.run(command,cwd=root,capture_output=True,text=True)
  if audit.returncode:raise RuntimeError('Portable audit failed: '+audit.stderr+audit.stdout)
 archive=root/out;manifest=archive.with_suffix('.json');report=json.loads(manifest.read_text())
 import shutil
 shutil.copy2(__file__,archive/'sequence-script.py')
 report['files']=[{'path':str(p.relative_to(root)),'sha256':hashlib.sha256(p.read_bytes()).hexdigest(),'bytes':p.stat().st_size} for p in sorted(archive.iterdir()) if p.is_file()]
 manifest.write_text(json.dumps(report,indent=2)+'\n')
 state['evidence']=str(manifest.relative_to(root));state['portable_audits_consistent']=True;save()
except BaseException as error:
 state['lifecycle']='failed';state['error']=repr(error);save();raise
