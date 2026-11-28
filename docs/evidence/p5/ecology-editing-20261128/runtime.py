import subprocess,json,datetime,sys
from pathlib import Path
root=Path(__file__).resolve().parent
records=[]
for kind,artifact in [('paper','paper-1.21.11-132.jar'),('folia','folia-1.21.11-14.jar')]:
 runtime=Path('/home/add/StarGenesis/.work/workshop-final-console-'+kind)
 cmd=['node','scripts/ecology_population_smoke.mjs','--kind',kind,'--java','/usr/lib/jvm/java-21-openjdk-amd64/bin/java','--server-jar','/home/add/StarGenesis/.work/server-artifacts/'+artifact,'--plugin-jar',str(root/'java21/plugin.jar'),'--runtime-directory',str(runtime),'--directory',str(root/('runtime-'+kind)),'--result',str(root/(kind+'-runtime.json')),'--eula',str(runtime/'eula.txt'),'--editing-boundaries']
 record={'command':cmd,'started_utc':datetime.datetime.now(datetime.timezone.utc).isoformat()}
 with (root/(kind+'-worker.log')).open('w') as log:
  p=subprocess.Popen(cmd,stdout=log,stderr=subprocess.STDOUT);record['pid']=p.pid;record['exit_code']=p.wait()
 record['finished_utc']=datetime.datetime.now(datetime.timezone.utc).isoformat();records.append(record)
 (root/'runtime-commands.json').write_text(json.dumps(records,indent=2)+'\n')
 print(kind,(root/(kind+'-worker.log')).read_text(),flush=True)
 if record['exit_code']:sys.exit(record['exit_code'])
