from pathlib import Path
import datetime,hashlib,json,statistics,subprocess
root=Path(__file__).resolve().parent;repo=Path.cwd();records=[]
java21=Path('/usr/lib/jvm/java-21-openjdk-amd64/bin')
def run(label,cmd):
 record={'label':label,'command':list(map(str,cmd)),'started_utc':datetime.datetime.now(datetime.timezone.utc).isoformat()}
 with (root/(label+('.json' if label.startswith('bench-') else '.log'))).open('w') as log,(root/(label+'.stderr')).open('w') as err:
  p=subprocess.Popen(record['command'],stdout=log,stderr=err);record['pid']=p.pid;record['exit_code']=p.wait()
 record['finished_utc']=datetime.datetime.now(datetime.timezone.utc).isoformat();records.append(record)
 (root/'probe-commands.json').write_text(json.dumps(records,indent=2)+'\n')
 if record['exit_code']:raise RuntimeError(record)
 print(label,'passed',flush=True)
run('compile',[java21/'javac','-cp',root/'baseline/java21.jar','-d',root/'classes',repo/'scripts/fixtures/ArenaSnapshotProbe.java'])
versions=[('old',java21/'java',root/'baseline/java21.jar'),('new',java21/'java',root/'java21/plugin.jar'),('new25',Path('/opt/java/zulu25/bin/java'),root/'java25/plugin.jar')]
def cmd(version,*args):
 label,java,jar=version
 return [java,'-Xms256m','-Xmx512m','-XX:ActiveProcessorCount=2','-cp',str(root/'classes')+':'+str(jar),'dev.stargenesis.paper.ArenaSnapshotProbe',*map(str,args)]
run('fixtures',cmd(versions[0],'fixtures',root/'inputs'))
for version in versions:run('trace-'+version[0],cmd(version,'trace',root/'inputs',root/('trace-'+version[0])))
comparison={}
for old in sorted((root/'trace-old').iterdir()):
 digests={label:hashlib.sha256((root/('trace-'+label)/old.name).read_bytes()).hexdigest() for label,_,_ in versions}
 assert len(set(digests.values()))==1,(old,digests)
 comparison[old.name]=digests['old']
(root/'trace-comparison.json').write_text(json.dumps(comparison,indent=2)+'\n')
for cycle in range(3):
 for fixture in ['starter','dense']:
  for operation in ['snapshot','copy','pending','timeout']:
   warmup,iterations=(30000,10000) if operation=='snapshot' else (1500,500)
   for version in (versions[:2] if cycle%2==0 else list(reversed(versions[:2]))):
    run(f'bench-{fixture}-{operation}-{cycle}-{version[0]}',cmd(version,'bench',root/'inputs',fixture,operation,warmup,5,iterations))
summary={}
for fixture in ['starter','dense']:
 for operation in ['snapshot','copy','pending','timeout']:
  item={}
  for version in ['old','new']:
   samples=[]
   for cycle in range(3):samples.extend(json.loads((root/f'bench-{fixture}-{operation}-{cycle}-{version}.json').read_text())['samples'])
   item[version]={key:statistics.median(s[key] for s in samples) for key in ['ns_per_operation','bytes_per_operation']}
  summary[fixture+'-'+operation]=item
(root/'measurement.json').write_text(json.dumps({'method':'3 independent JVMs per fixture/operation/artifact; alternating old/new order; snapshot 30000 warmups + 5x10000, others 1500 + 5x500; median of round means; room copy and checkpoint construction included for copy/pending/timeout; shared host, no disk/network/server acceptance','results':summary},indent=2)+'\n')
print(json.dumps(summary,indent=2),flush=True)
