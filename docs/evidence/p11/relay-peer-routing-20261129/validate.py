import subprocess,sys
from run import ROOT,WORK,run
run('archive-first',[sys.executable,'-B',str(WORK/'archive-first.py')])
run('artifact-check',[sys.executable,'-B',str(WORK/'artifacts.py')])
run('benchmark',[sys.executable,'-B',str(WORK/'benchmark.py')])
run('runtime-sequence',[sys.executable,'-B',str(WORK/'runtime-sequence.py')])
# Protocol HMAC audit may already be completed while independent functional runs continue.
if not (WORK/'hmac-validation-command.json').exists():
 run('hmac-validation',[sys.executable,'-B',str(WORK/'verify_hmac.py')])
