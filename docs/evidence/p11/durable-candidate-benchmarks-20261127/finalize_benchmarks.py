"""Archive the existing sequence once its four original profiles and numerical reviews have ended."""
from pathlib import Path
from datetime import datetime,timezone
import json,os,subprocess,time
work=Path(__file__).resolve().parent;root=work.parents[1];path=work/'finalization.json';assert not path.exists()
state={'pid':os.getpid(),'started_at':datetime.now(timezone.utc).isoformat(),'state':'waiting-for-original-sequence'}
def save():path.write_text(json.dumps(state,indent=2)+'\n')
save()
try:
 while True:
  sequence=json.loads((work/'sequence.json').read_text())
  assert sequence['lifecycle']!='failed',sequence.get('error')
  if sequence['lifecycle']=='completed' and not Path('/proc',str(sequence['coordinator_pid'])).exists():break
  time.sleep(10)
 state['state']='archiving';save()
 for script in ['archive_completed.py','relocate_archive.py']:
  with (work/('finalize-'+script.removesuffix('.py')+'.log')).open('x') as output:
   result=subprocess.run(['python3','-B',str(work/script)],cwd=root,stdout=output,stderr=subprocess.STDOUT)
  assert result.returncode==0,script
 state['state']='completed';state['passed']=True;state['finished_at']=datetime.now(timezone.utc).isoformat();save()
 print('Completed archive and relocated audits; original workload outcomes preserved',flush=True)
except BaseException as error:
 state['state']='failed';state['error']=repr(error);save();raise
