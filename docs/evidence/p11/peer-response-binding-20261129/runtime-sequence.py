import subprocess,sys
from run import ROOT,WORK
for label in ['paper-factory','folia-factory','paper-arena','folia-arena']:
 result=subprocess.run([sys.executable,'-B',str(WORK/'runtime.py'),label],cwd=ROOT)
 if result.returncode: raise SystemExit(result.returncode)
