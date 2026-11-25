from pathlib import Path
import subprocess,json,socket,os,datetime,hashlib
root=Path('/home/add/stargenesis');state_path=root/'.work/relay-storage-paths-runtime-v3-sequence-20261125.json'
assert not state_path.exists()
build=json.loads((root/'.work/relay-storage-paths-build-sequence-20261125.json').read_text())
assert build['lifecycle']=='completed' and build['passed']
expected=build['builds'][0]['plugin_sha256']
assert hashlib.sha256((root/'.work/relay-storage-paths-java21.jar').read_bytes()).hexdigest()==expected
frozen_files=['scripts/protocol_proxy_smoke.mjs','scripts/relay_outbox_path_scenario.mjs','scripts/arena_cluster_runtime.mjs','scripts/arena_proxy_smoke_scenario.mjs','scripts/protocol_proxy_smoke_helpers.mjs','scripts/server_benchmark.mjs','scripts/fixtures/arena-input/ArenaInputFixture.java','scripts/fixtures/arena-input/plugin.yml']
frozen_hashes={name:hashlib.sha256((root/name).read_bytes()).hexdigest() for name in frozen_files}
state={'scope':'Shared host functional outbox path fault and relay regression. No real settlement, human, power loss or performance acceptance. Frozen P11 results do not apply to this build.','source_sha256':frozen_hashes,'predecessor':'relay-storage-paths-runtime-v2-sequence-20261125.json','plugin_sha256':expected,'lifecycle':'running','worker_pid':os.getpid(),'runs':[],'started_at':datetime.datetime.now(datetime.timezone.utc).isoformat()}
def save():
 temp=state_path.with_suffix('.tmp');temp.write_text(json.dumps(state,indent=2)+'\n');temp.replace(state_path)
save()
try:
 for mode,kind,build in [(mode,kind,build) for mode in ['protocol','factory','arena'] for kind,build in [('paper',132),('folia',14)] if (mode,kind)!=('protocol','paper')]:
  assert all(hashlib.sha256((root/name).read_bytes()).hexdigest()==digest for name,digest in frozen_hashes.items())
  while True:
   sockets=[]
   try:
    first=socket.socket();sockets.append(first);first.bind(('127.0.0.1',0));port=first.getsockname()[1]
    if port>65533:continue
    for number in [port+1,port+2]:
     sock=socket.socket();sockets.append(sock);sock.bind(('127.0.0.1',number))
    break
   except OSError:pass
   finally:
    for sock in sockets:sock.close()
  prefix=f'relay-storage-paths-runtime-v3-{mode}-{kind}-20261125';runtime=Path(f'/home/add/StarGenesis/.work/workshop-final-console-{kind}')
  command=['node','scripts/protocol_proxy_smoke.mjs','--kind',kind,'--java','/usr/lib/jvm/java-21-openjdk-amd64/bin/java','--jcmd','/usr/lib/jvm/java-21-openjdk-amd64/bin/jcmd','--server-jar',f'/home/add/StarGenesis/.work/server-artifacts/{kind}-1.21.11-{build}.jar','--backend-jar',str(runtime/f'versions/1.21.11/{kind}-1.21.11.jar'),'--velocity-jar',str(root/'.work/server-artifacts/velocity-3.5.1-615.jar'),'--plugin-jar',str(root/'.work/relay-storage-paths-java21.jar'),'--runtime-directory',str(runtime),'--directory',str(root/'.work'/prefix),'--result',str(root/'.work'/f'{prefix}.json'),'--port',str(port),'--accept-eula','--relay-submissions','--relay-path-checks']
  if mode=='factory':command+=['--factory-only','--factory-admission','--factory-state-faults']
  if mode=='arena':command+=['--arena-only']
  if mode=='protocol':command+=['--protocol-tasks','--protocol-storage-faults','--player-state-faults']
  record={'mode':mode,'kind':kind,'command':command,'started_at':datetime.datetime.now(datetime.timezone.utc).isoformat()};state['runs'].append(record);save()
  with (root/'.work'/f'{prefix}-launch.log').open('x') as log:
   process=subprocess.Popen(command,cwd=root,stdin=subprocess.DEVNULL,stdout=log,stderr=subprocess.STDOUT);record['worker_pid']=process.pid;save();record['exit_code']=process.wait()
  result=json.loads((root/'.work'/f'{prefix}.json').read_text());record['passed']=result['passed'];record['finished_at']=datetime.datetime.now(datetime.timezone.utc).isoformat();record['checks']=len(result['checks']);save()
  assert record['exit_code']==0 and record['passed'],prefix
 state['lifecycle']='completed';state['passed']=True
except BaseException as failure:
 state['lifecycle']='failed';state['passed']=False;state['error']=repr(failure)
finally:
 state['finished_at']=datetime.datetime.now(datetime.timezone.utc).isoformat();save()
