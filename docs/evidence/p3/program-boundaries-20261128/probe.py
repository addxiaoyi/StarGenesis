import datetime,json,subprocess,sys
from pathlib import Path
root=Path(__file__).resolve().parent
artifacts={'old21':('/usr/lib/jvm/java-21-openjdk-amd64/bin/java',root/'baseline/java21.jar'),'new21':('/usr/lib/jvm/java-21-openjdk-amd64/bin/java',root/'java21/plugin.jar'),'old25':('/opt/java/zulu25/bin/java',root/'baseline/java25.jar'),'new25':('/opt/java/zulu25/bin/java',root/'java25/plugin.jar')}
records=[]
def run(label,artifact,*args):
 java,jar=artifacts[artifact];cmd=[java,'-Xms64m','-Xmx256m','-XX:ActiveProcessorCount=2','-cp',str(root/'probe-classes')+':'+str(jar),'ProgramBoundaryProbe',*map(str,args)]
 record={'label':label,'artifact':artifact,'command':cmd,'started_utc':datetime.datetime.now(datetime.timezone.utc).isoformat()}
 with (root/(label+'.log')).open('w') as log:
  p=subprocess.Popen(cmd,stdout=log,stderr=subprocess.STDOUT);record['pid']=p.pid;record['exit_code']=p.wait()
 record['finished_utc']=datetime.datetime.now(datetime.timezone.utc).isoformat();records.append(record)
 (root/('probe-'+sys.argv[1]+'-commands.json')).write_text(json.dumps(records,indent=2)+'\n')
 if record['exit_code']:raise RuntimeError(record)
if sys.argv[1]=='verify':
 run('prepare','old21','prepare',root/'fixtures')
 for artifact in artifacts:run('verify-'+artifact,artifact,'verify',root/'fixtures',root/'parity'/artifact)
 for count in [64,256]:
  first=root/'parity/old21'/('history-'+str(count))
  for artifact in ['new21','old25','new25']:
   for file in first.iterdir():assert file.read_bytes()==(root/'parity'/artifact/('history-'+str(count))/file.name).read_bytes(),str(file)
 for artifact in artifacts:
  data=json.loads((root/'parity'/artifact/'boundaries.json').read_text())
  fixed=artifact.startswith('new')
  for excess in [1,32,64]:
   assert data['seal_'+str(excess)]['rejected']==fixed
   if not fixed:assert data['seal_'+str(excess)]=={'rejected':False,'sealed_bytes':262144+excess,'reloadable':False}
  for key in ['growth_rejected','growth_preserves_checkpoint','growth_reloadable','preview_preserved','preview_save_original']:assert data[key]==fixed,(artifact,key)
 print('Boundary differences verified; 48 valid editor checkpoints and 96 design JSON outputs identical across old/new JDKs',flush=True)
elif sys.argv[1]=='measure':
 for count in [64,256]:
  for repetition in range(3):
   order=list(artifacts) if repetition%2==0 else list(reversed(artifacts))
   for artifact in order:run(f'measure-{count}-{artifact}-{repetition}',artifact,'measure',root/'fixtures'/f'history-{count}.editor',500,100)
 print('24 independent measurement JVMs complete',flush=True)
else:raise ValueError(sys.argv[1])
