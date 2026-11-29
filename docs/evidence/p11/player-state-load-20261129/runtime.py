import hashlib,json,socket,sys
from run import ROOT,WORK,run
sys.path[:0]=[str(WORK/'tools'),str(WORK/'reviewers')]
from audit_benchmark_evidence import audit as metrics
from audit_personal_records import audit as records
from audit_transition_fields import audit as fields
sha=lambda p:hashlib.sha256(p.read_bytes()).hexdigest()
assert json.loads((WORK/'measurement-sequence-command.json').read_text())['exit_code']==0
plugin=WORK/'java21/plugin.jar';digest=sha(plugin)
plan=dict(plugin_sha256=digest,duration_seconds=120,g1_reserve_percent=None,
 scope='Player-state load allocation regression on shared host; four offline non-operator clients, six personal domains. Default G1/512MiB and original 480MiB gate. No JFR, no new 30-minute, target-hardware or human acceptance; not a paired server speed comparison.')
(WORK/'runtime-plan.json').write_text(json.dumps(plan,indent=2)+'\n')
state=dict(lifecycle='running',completed=[])
def save():(WORK/'runtime-state.json').write_text(json.dumps(state,indent=2)+'\n')
save()
try:
 for kind in ['paper','folia']:
  label=kind+'-personal';state['current']=label;save()
  with socket.socket() as sock:sock.bind(('127.0.0.1',0));port=sock.getsockname()[1]
  command=['node',str(WORK/'tools/server_benchmark.mjs'),'--kind',kind,'--workload','personal-storage',
   '--server-jar','/home/add/StarGenesis/.work/server-artifacts/'+kind+'-1.21.11-'+('132' if kind=='paper' else '14')+'.jar',
   '--runtime-directory','/home/add/StarGenesis/.work/workshop-final-console-'+kind,'--plugin-jar',str(plugin),
   '--directory',str(WORK/label),'--result',str(WORK/(label+'.json')),'--java','/usr/lib/jvm/java-21-openjdk-amd64/bin/java',
   '--port',str(port),'--duration-seconds','120','--sample-seconds','15','--memory-sample-seconds','15','--work-interval-seconds','2',
   '--gc-log','--allow-concurrent-java','--environment-note',plan['scope'],'--accept-eula']
  try:run(label,command)
  except SystemExit as error:
   if error.code!=1:raise
  raw=json.loads((WORK/(label+'.json')).read_text())
  assert raw['lifecycle']=='completed' and not raw.get('error') and not raw.get('cleanup_errors') and raw['server_exit']['code']==0
  review=metrics(raw,(WORK/label/'benchmark-gc.log').read_text().splitlines(),digest);assert review['evidence_consistent'],review['issues']
  persisted=records(WORK/label,raw['workload']);persisted['document_transitions']=fields(WORK/label)
  for suffix,value in [('metrics',review),('records',persisted)]: (WORK/(label+'-'+suffix+'.json')).write_text(json.dumps(value,indent=2)+'\n')
  state['completed'].append(label);save()
 state['lifecycle']='completed';save()
except BaseException as error:
 state.update(lifecycle='failed',error=repr(error));save();raise
