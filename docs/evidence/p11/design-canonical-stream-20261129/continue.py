import json,sys,time
from pathlib import Path
from run import ROOT,WORK,run
while True:
 state=json.loads((WORK/'build-sequence-command.json').read_text())
 if 'exit_code' in state:
  assert state['exit_code']==0,state
  break
 assert Path('/proc',str(state['pid'])).exists(),'Build exited without final result'
 time.sleep(2)
run('validation',[sys.executable,'-B',str(WORK/'validate.py')])
run('independent-codec-review',[sys.executable,'-B',str(WORK/'review_codec.py'),str(WORK)])
run('measurement',[sys.executable,'-B',str(WORK/'measure.py')])
run('measurement-summary',[sys.executable,'-B',str(WORK/'summarize.py')])
run('runtime-sequence',[sys.executable,'-B',str(WORK/'runtime.py')])
print('Validation, measurement and runtime finished',flush=True)
