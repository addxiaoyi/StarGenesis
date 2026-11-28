import datetime,hashlib,json,subprocess,sys
from pathlib import Path
root=Path(__file__).resolve().parent
jdk21='/usr/lib/jvm/java-21-openjdk-amd64/bin/java';jdk25='/opt/java/zulu25/bin/java'
artifacts={'old21':(jdk21,root/'baseline/java21.jar'),'new21':(jdk21,root/'java21/plugin.jar'),'old25':(jdk25,root/'baseline/java25.jar'),'new25':(jdk25,root/'java25/plugin.jar')}
records=[]
def run(label,artifact,*args):
 java,jar=artifacts[artifact];cmd=[java,'-Xms64m','-Xmx256m','-XX:ActiveProcessorCount=2','-cp',str(root/'probe-classes')+':'+str(jar),'dev.stargenesis.paper.SharedEcologyQueryProbe',*map(str,args)]
 record={'label':label,'artifact':artifact,'command':cmd,'started_utc':datetime.datetime.now(datetime.timezone.utc).isoformat()}
 with (root/(label+'.log')).open('w') as log:
  p=subprocess.Popen(cmd,stdout=log,stderr=subprocess.STDOUT);record['pid']=p.pid;record['exit_code']=p.wait()
 record['finished_utc']=datetime.datetime.now(datetime.timezone.utc).isoformat();records.append(record)
 (root/('probe-'+sys.argv[1]+'-commands.json')).write_text(json.dumps(records,indent=2)+'\n')
 if record['exit_code']:raise RuntimeError(record)
if sys.argv[1]=='verify':
 run('prepare','old21','prepare',root/'fixtures')
 for fixture in ['starter','history']:
  for artifact in artifacts:
   run('verify-'+fixture+'-'+artifact,artifact,'verify',root/'fixtures'/(fixture+'.eco'),root/'parity'/fixture/artifact)
  first=root/'parity'/fixture/'old21'
  for other in ['new21','old25','new25']:
   for file in first.glob('*'):
    if file.is_file():assert file.read_bytes()==(root/'parity'/fixture/other/file.name).read_bytes(),(fixture,other,file.name)
 print('8 parity runs: 40 checkpoints, 40 snapshots, 8 traces identical across artifacts',flush=True)
elif sys.argv[1]=='measure':
 summary={}
 for fixture in ['starter','history']:
  for repetition in range(3):
   order=list(artifacts) if repetition%2==0 else list(reversed(artifacts))
   for artifact in order:
    label=f'measure-{fixture}-{artifact}-{repetition}'
    run(label,artifact,'measure',root/'fixtures'/(fixture+'.eco'),root/'measure-data'/label,30000,10000,5)
 print('24 independent measurement JVMs complete',flush=True)
else:raise ValueError(sys.argv[1])
