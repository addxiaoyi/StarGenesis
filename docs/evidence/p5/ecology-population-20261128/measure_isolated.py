from pathlib import Path
import subprocess,json,datetime,statistics,sys
root=Path(__file__).resolve().parent
jdk='/usr/lib/jvm/java-21-openjdk-amd64/bin/'
classes=root/'probe-classes'
records=[]
def run(cmd,path):
 record={'command':cmd,'started_utc':datetime.datetime.now(datetime.timezone.utc).isoformat()}
 with path.open('w') as output:
  p=subprocess.Popen(cmd,stdout=output,stderr=subprocess.STDOUT);record['pid']=p.pid;record['exit_code']=p.wait()
 record['finished_utc']=datetime.datetime.now(datetime.timezone.utc).isoformat();records.append(record)
 (root/'isolated-probe-commands.json').write_text(json.dumps(records,indent=2)+'\n')
 if record['exit_code']:
  print(path.read_text());sys.exit(record['exit_code'])
run([jdk+'javac','-cp',str(root/'baseline/java21.jar'),'-d',str(classes),'scripts/fixtures/EcologyLifecycleProbe.java'],root/'isolated-probe-compile.log')
for iteration in range(1,4):
 for fixture in ['idle','history']:
  for operation in ['snapshot','resume','step']:
   labels=['baseline','java21'] if iteration%2 else ['java21','baseline']
   for label in labels:
    jar=root/'baseline/java21.jar' if label=='baseline' else root/'java21/plugin.jar'
    cmd=[jdk+'java','-Xms128m','-Xmx256m','-XX:ActiveProcessorCount=2','-cp',str(classes)+':'+str(jar),'dev.stargenesis.paper.EcologyLifecycleProbe',str(root/'inputs'/(fixture+'.checkpoint')),'3000','500','5',operation]
    run(cmd,root/label/(fixture+'-'+operation+'-'+str(iteration)+'.ndjson'))
 print('Independent JVM pair',iteration,'complete',flush=True)
results={}
for fixture in ['idle','history']:
 results[fixture]={}
 for label in ['baseline','java21']:
  values={}
  for operation in ['snapshot','resume','step']:
   rows=[json.loads(line) for path in (root/label).glob(fixture+'-'+operation+'-*.ndjson') for line in path.read_text().splitlines()]
   samples=[r for r in rows if r.get('operation')==operation];assert len(samples)==15
   inputs=[r for r in rows if 'input_sha256' in r];assert len(inputs)==3 and all(r==inputs[0] for r in inputs)
   outputs=list({r['next_checkpoint_sha256'] for r in rows if 'next_checkpoint_sha256' in r});assert len(outputs)==1
   values[operation]={'samples':15,'median_ns_per_op':statistics.median(r['ns_per_op'] for r in samples),'median_bytes_per_op':statistics.median(r['bytes_per_op'] for r in samples),'min_ns_per_op':min(r['ns_per_op'] for r in samples),'max_ns_per_op':max(r['ns_per_op'] for r in samples),'input':inputs[0],'next_checkpoint_sha256':outputs[0]}
  results[fixture][label]=values
 for operation in ['snapshot','resume','step']:
  old,new=results[fixture]['baseline'][operation],results[fixture]['java21'][operation]
  assert old['input']==new['input'] and old['next_checkpoint_sha256']==new['next_checkpoint_sha256']
(root/'measurement-isolated.json').write_text(json.dumps(results,indent=2)+'\n')
for fixture,by_label in results.items():
 for operation in ['snapshot','resume','step']:
  print(fixture,operation,{label:{k:by_label[label][operation][k] for k in ['median_ns_per_op','median_bytes_per_op']} for label in by_label},flush=True)
