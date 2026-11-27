"""Finalize only after all original regression workers and independent reviews succeed."""
from pathlib import Path
from datetime import datetime,timezone
import json,os,subprocess,time
work=Path(__file__).resolve().parent;root=work.parents[1];path=work/'finalization.json';assert not path.exists()
state={'pid':os.getpid(),'started_at':datetime.now(timezone.utc).isoformat(),'state':'waiting-for-reviews'}
def save():path.write_text(json.dumps(state,indent=2)+'\n')
save()
try:
 while True:
  review=json.loads((work/'pending-reviews.json').read_text())
  assert 'error' not in review,review.get('error')
  if review.get('passed'):break
  time.sleep(5)
 state['state']='archiving';save()
 for script in ['archive_completed.py','relocate_audit.py']:
  output=work/('finalize-'+script.removesuffix('.py')+'.log')
  with output.open('x') as stream:
   result=subprocess.run(['python3','-B',str(work/script)],cwd=root,stdout=stream,stderr=subprocess.STDOUT)
  assert result.returncode==0,str(output)
 state['state']='completed';state['passed']=True;state['finished_at']=datetime.now(timezone.utc).isoformat();save()
 print('Completed archive and relocated negative audits',flush=True)
except BaseException as error:
 state['state']='failed';state['error']=repr(error);save();raise
