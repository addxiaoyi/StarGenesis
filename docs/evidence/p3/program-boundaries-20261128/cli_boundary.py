import datetime,hashlib,json,subprocess
from pathlib import Path
root=Path(__file__).resolve().parent;output=root/'cli-boundary';output.mkdir()
records=[]
for artifact,java,jar in [('old21','/usr/lib/jvm/java-21-openjdk-amd64/bin/java',root/'baseline/java21.jar'),('new21','/usr/lib/jvm/java-21-openjdk-amd64/bin/java',root/'java21/plugin.jar'),('new25','/opt/java/zulu25/bin/java',root/'java25/plugin.jar')]:
 for excess in [1,32,64]:
  target=output/f'{artifact}-{excess}.json';input=root/'fixtures'/f'overflow-{excess}.json'
  cmd=['node','scripts/design_exchange.mjs','seal','--java',java,'--validator-jar',str(jar),'--input',str(input),'--out',str(target)]
  record={'command':cmd,'artifact':artifact,'excess':excess,'started_utc':datetime.datetime.now(datetime.timezone.utc).isoformat()}
  with (output/f'{artifact}-{excess}.log').open('w') as log:
   p=subprocess.Popen(cmd,stdout=log,stderr=subprocess.STDOUT);record['pid']=p.pid;record['exit_code']=p.wait()
  record['finished_utc']=datetime.datetime.now(datetime.timezone.utc).isoformat();record['output_exists']=target.exists()
  if target.exists():record['output_bytes']=target.stat().st_size;record['output_sha256']=hashlib.sha256(target.read_bytes()).hexdigest()
  records.append(record);(root/'cli-commands.json').write_text(json.dumps(records,indent=2)+'\n')
  assert (record['exit_code']==0)==artifact.startswith('old') and target.exists()==artifact.startswith('old')
  if target.exists():assert target.stat().st_size==262144+excess
print('CLI old plugin created oversized files; new Java21/25 refused all six without creating output')
