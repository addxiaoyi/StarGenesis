"""Audit each remaining already-authorized runtime once its original worker has exited successfully."""
from pathlib import Path
from datetime import datetime,timezone
import hashlib,json,subprocess,time
work=Path(__file__).resolve().parent;plan=json.loads((work/'plan.json').read_text())
pending=['cluster-folia-01','ecology-folia-01','sdk-paper-01','sdk-folia-01','review-paper-01','review-folia-01','archive-paper-01','archive-folia-01']
state={'started_at':datetime.now(timezone.utc).isoformat(),'pending':pending.copy(),'completed':[]}
status=work/'pending-reviews.json';assert not status.exists()
status.write_text(json.dumps(state,indent=2)+'\n')
def run(command,log):
 with log.open('x') as output:result=subprocess.run(command,stdout=output,stderr=subprocess.STDOUT)
 assert result.returncode==0,(command,str(log))
try:
 while pending:
  progress=False
  for name in list(pending):
   worker_path=work/(name+'-worker.json')
   if not worker_path.exists():continue
   worker=json.loads(worker_path.read_text())
   if worker['exit_code'] is None:continue
   assert worker['exit_code']==0,name
   raw=json.loads((work/(name+'.json')).read_text());assert raw['passed'],name
   script=plan['tasks'][name][1];assert worker['script_sha256']==plan['sources'][script]
   mode=name.split('-')[0]
   if mode=='cluster':
    run(['python3','-B',str(work/'stage_proxy_review.py'),name],work/(name+'-stage-review.log'))
   elif mode in ['ecology','sdk']:
    run(['python3','-B',str(work/'stage_service_review.py'),name],work/(name+'-stage-review.log'))
    run(['python3','-B',str(work/'review/services/review_run.py'),str(work/'review/services'/name),
      '--mode',mode,'--output',str(work/(name+'-independent-review.json'))],work/(name+'-review.log'))
   else:
    run(['python3','-B',str(work/'stage_design_review.py'),name],work/(name+'-stage-review.log'))
    command=['python3','-B','-c',
      'import json,sys;from pathlib import Path;sys.path.insert(0,sys.argv[1]);import audit_runtime;print(json.dumps(audit_runtime.audit(Path(sys.argv[2])),indent=2))',
      str(work/'review/design'),str(work/'review/design'/name)]
    run(command,work/(name+'-independent-review.json'))
   pending.remove(name);state['pending']=pending.copy();state['completed'].append(name)
   state['updated_at']=datetime.now(timezone.utc).isoformat();status.write_text(json.dumps(state,indent=2)+'\n')
   print(json.dumps({'audited':name}),flush=True);progress=True
  if not progress:time.sleep(5)
 state['finished_at']=datetime.now(timezone.utc).isoformat();state['passed']=True
except BaseException as error:
 state['error']=repr(error);state['passed']=False
 raise
finally:status.write_text(json.dumps(state,indent=2)+'\n')
