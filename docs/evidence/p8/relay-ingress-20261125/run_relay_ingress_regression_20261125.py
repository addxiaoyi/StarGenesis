from pathlib import Path
import subprocess,json,socket,os,datetime,hashlib,time
root=Path('/home/add/stargenesis');state_path=root/'.work/relay-ingress-regression-sequence-20261125.json'
assert not state_path.exists()
expected='deb6b69295102eec15e9dbbab5ed19948133bd7e6a9ceabe2d8fe48594b583e8'
assert hashlib.sha256((root/'.work/p8-relay-ingress-java21.jar').read_bytes()).hexdigest()==expected
state={'plugin_sha256':expected,'lifecycle':'waiting','worker_pid':os.getpid(),'runs':[],'started_at':datetime.datetime.now(datetime.timezone.utc).isoformat()}
def save():
 temp=state_path.with_suffix('.tmp');temp.write_text(json.dumps(state,indent=2)+'\n');temp.replace(state_path)
save()
try:
 predecessor=root/'.work/p8-relay-ingress-runtime-sequence-20261125.json'
 previous=json.loads(predecessor.read_text());previous_pid=previous['worker_pid']
 previous_proc=Path('/proc',str(previous_pid));previous_start=(previous_proc/'stat').read_text().split(') ',1)[1].split()[19]
 state['predecessor_worker_pid']=previous_pid;state['predecessor_start_ticks']=previous_start;save()
 while previous_proc.exists():
  assert (previous_proc/'stat').read_text().split(') ',1)[1].split()[19]==previous_start
  time.sleep(5)
 previous=json.loads(predecessor.read_text());assert previous['lifecycle']=='completed' and previous['passed']
 state['lifecycle']='running';save()
 for mode,kind,build in [('protocol','paper',132),('protocol','folia',14),('factory','paper',132),('factory','folia',14)]:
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
  prefix=f'relay-ingress-regression-{mode}-{kind}-20261125';runtime=Path(f'/home/add/StarGenesis/.work/workshop-final-console-{kind}')
  command=['node','scripts/protocol_proxy_smoke.mjs','--kind',kind,'--java','/usr/lib/jvm/java-21-openjdk-amd64/bin/java','--jcmd','/usr/lib/jvm/java-21-openjdk-amd64/bin/jcmd','--server-jar',f'/home/add/StarGenesis/.work/server-artifacts/{kind}-1.21.11-{build}.jar','--backend-jar',str(runtime/f'versions/1.21.11/{kind}-1.21.11.jar'),'--velocity-jar',str(root/'.work/server-artifacts/velocity-3.5.1-615.jar'),'--plugin-jar',str(root/'.work/p8-relay-ingress-java21.jar'),'--runtime-directory',str(runtime),'--directory',str(root/'.work'/prefix),'--result',str(root/'.work'/f'{prefix}.json'),'--port',str(port),'--accept-eula']
  if mode=='factory':command+=['--factory-only']
  record={'mode':mode,'kind':kind,'command':command};state['runs'].append(record);save()
  with (root/'.work'/f'{prefix}-launch.log').open('x') as log:
   process=subprocess.Popen(command,cwd=root,stdin=subprocess.DEVNULL,stdout=log,stderr=subprocess.STDOUT);record['worker_pid']=process.pid;save();record['exit_code']=process.wait()
  result=json.loads((root/'.work'/f'{prefix}.json').read_text());record['passed']=result['passed'];save()
  assert record['exit_code']==0 and record['passed'],prefix
 state['lifecycle']='completed';state['passed']=True
except BaseException as failure:
 state['lifecycle']='failed';state['passed']=False;state['error']=repr(failure)
finally:
 state['finished_at']=datetime.datetime.now(datetime.timezone.utc).isoformat();save()
