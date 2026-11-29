import subprocess,sys
from run import ROOT,WORK
# Disjoint ports and runtime directories; functional checks start only after timing measurements finish.
for labels in [('paper-protocol','folia-protocol'),('paper-factory','folia-factory'),('paper-arena','folia-arena'),('paper-cluster',)]:
 processes=[subprocess.Popen([sys.executable,'-B',str(WORK/'runtime.py'),label],cwd=ROOT) for label in labels]
 exits=[process.wait() for process in processes]
 if any(exits):raise SystemExit(next(code for code in exits if code))
