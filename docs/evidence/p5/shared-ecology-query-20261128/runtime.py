import subprocess,sys
from pathlib import Path
root=Path(__file__).resolve().parent
for kind,artifact in [('paper','paper-1.21.11-132.jar'),('folia','folia-1.21.11-14.jar')]:
 runtime=Path('/home/add/StarGenesis/.work/workshop-final-console-'+kind)
 cmd=[sys.executable,str(root/'run.py'),kind+'-runtime','node','scripts/shared_ecology_recovery_smoke.mjs','--kind',kind,'--java','/usr/lib/jvm/java-21-openjdk-amd64/bin/java','--server-jar','/home/add/StarGenesis/.work/server-artifacts/'+artifact,'--plugin-jar',str(root/'java21/plugin.jar'),'--runtime-directory',str(runtime),'--directory',str(root/('runtime-'+kind)),'--result',str(root/(kind+'-result.json')),'--eula',str(runtime/'eula.txt'),'--fault-seconds','30','--query-refresh']
 code=subprocess.call(cmd)
 if code:sys.exit(code)
