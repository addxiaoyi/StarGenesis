from pathlib import Path
import subprocess,json,datetime,statistics,hashlib,sys
root=Path(__file__).resolve().parent
jdk='/usr/lib/jvm/java-21-openjdk-amd64/bin/'
classes=root/'probe-classes';classes.mkdir()
records=[]
def run(cmd,path):
 record={'command':cmd,'started_utc':datetime.datetime.now(datetime.timezone.utc).isoformat()}
 with path.open('w') as output:
  p=subprocess.Popen(cmd,stdout=output,stderr=subprocess.STDOUT);record['pid']=p.pid;record['exit_code']=p.wait()
 record['finished_utc']=datetime.datetime.now(datetime.timezone.utc).isoformat();records.append(record)
 (root/'probe-commands.json').write_text(json.dumps(records,indent=2)+'\n')
 if record['exit_code']:
  print(path.read_text());sys.exit(record['exit_code'])
run([jdk+'javac','-cp',str(root/'baseline/java21.jar'),'-d',str(classes),'scripts/fixtures/EcologyLifecycleProbe.java'],root/'probe-compile.log')
def cmd(jar,*args):return [jdk+'java','-Xms128m','-Xmx256m','-XX:ActiveProcessorCount=2','-cp',str(classes)+':'+str(jar),'dev.stargenesis.paper.EcologyLifecycleProbe',*map(str,args)]
run(cmd(root/'baseline/java21.jar','prepare',root/'inputs'),root/'prepare.log')
for label,jar in [('baseline',root/'baseline/java21.jar'),('java21',root/'java21/plugin.jar')]:
 run(cmd(jar,'lifecycle',root/label/'lifecycle'),root/label/'lifecycle.ndjson')
 for fixture in ['idle','history']:
  for iteration in range(1,4):
   run(cmd(jar,root/'inputs'/(fixture+'.checkpoint'),200,250,5),root/label/(fixture+'-'+str(iteration)+'.ndjson'))
 print(label,'probe complete',flush=True)
results={}
for fixture in ['idle','history']:
 results[fixture]={}
 for label in ['baseline','java21']:
  rows=[json.loads(line) for path in (root/label).glob(fixture+'-*.ndjson') for line in path.read_text().splitlines()]
  inputs=[r for r in rows if 'input_sha256' in r]
  assert len(inputs)==3 and all(r['input_sha256']==inputs[0]['input_sha256'] and r['state_hash']==inputs[0]['state_hash'] for r in inputs)
  results[fixture][label]={'input':inputs[0],'next_checkpoint_sha256':list({r['next_checkpoint_sha256'] for r in rows if 'next_checkpoint_sha256' in r})}
  for operation in ['snapshot','resume','step']:
   samples=[r for r in rows if r.get('operation')==operation];assert len(samples)==15
   results[fixture][label][operation]={'samples':15,'median_ns_per_op':statistics.median(r['ns_per_op'] for r in samples),'median_bytes_per_op':statistics.median(r['bytes_per_op'] for r in samples),'min_ns_per_op':min(r['ns_per_op'] for r in samples),'max_ns_per_op':max(r['ns_per_op'] for r in samples)}
 assert results[fixture]['baseline']['input']['input_sha256']==results[fixture]['java21']['input']['input_sha256']
 assert results[fixture]['baseline']['next_checkpoint_sha256']==results[fixture]['java21']['next_checkpoint_sha256']
(root/'measurement.json').write_text(json.dumps(results,indent=2)+'\n')
print(json.dumps(results,indent=2),flush=True)
