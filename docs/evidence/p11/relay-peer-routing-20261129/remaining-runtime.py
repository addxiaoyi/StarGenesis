import subprocess,sys
from run import ROOT,WORK
for labels in [('paper-factory','folia-factory'),('paper-arena','folia-arena'),('paper-cluster',)]:
 processes=[subprocess.Popen([sys.executable,'-B',str(WORK/'runtime.py'),label],cwd=ROOT) for label in labels]
 exits=[process.wait() for process in processes]
 if any(exits):raise SystemExit(next(code for code in exits if code))
