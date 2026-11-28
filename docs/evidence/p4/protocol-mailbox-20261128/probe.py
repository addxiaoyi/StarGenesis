import subprocess, json, datetime, hashlib, statistics
from pathlib import Path
root=Path(__file__).resolve().parent
repo=Path.cwd()
records=[]
java21=Path('/usr/lib/jvm/java-21-openjdk-amd64/bin')
def run(label,cmd):
    record={'label':label,'command':list(map(str,cmd)),'started_utc':datetime.datetime.now(datetime.timezone.utc).isoformat()}
    with (root/(label+'.json' if label.startswith(('bench-','boundary-')) else label+'.log')).open('w') as log, (root/(label+'.stderr')).open('w') as err:
        p=subprocess.Popen(record['command'],stdout=log,stderr=err);record['pid']=p.pid;record['exit_code']=p.wait()
    record['finished_utc']=datetime.datetime.now(datetime.timezone.utc).isoformat();records.append(record)
    (root/'probe-commands.json').write_text(json.dumps(records,indent=2)+'\n')
    if record['exit_code']:raise RuntimeError(record)
    print(label,'passed',flush=True)
run('compile',[java21/'javac','-cp',root/'baseline/java21.jar','-d',root/'classes',repo/'scripts/fixtures/ProtocolMailboxProbe.java'])
versions=[('old',java21/'java',root/'baseline/java21.jar'),('new',java21/'java',root/'java21/plugin.jar'),('new25',Path('/opt/java/zulu25/bin/java'),root/'java25/plugin.jar')]
def cmd(version,*args):
    label,java,jar=version
    return [java,'-Xms256m','-Xmx512m','-XX:ActiveProcessorCount=2','-cp',str(root/'classes')+':'+str(jar),'ProtocolMailboxProbe',*map(str,args)]
run('fixtures',cmd(versions[0],'fixtures',root/'inputs'))
for version in versions:
    label=version[0]
    run('trace-'+label,cmd(version,'trace',root/'inputs',root/('trace-'+label)))
    run('boundary-'+label,cmd(version,'boundaries',root/'inputs'))
comparison={}
for old in sorted((root/'trace-old').iterdir()):
    digests={label:hashlib.sha256((root/('trace-'+label)/old.name).read_bytes()).hexdigest() for label,_,_ in versions}
    assert len(set(digests.values()))==1,(old,digests)
    comparison[old.name]=digests['old']
(root/'trace-comparison.json').write_text(json.dumps(comparison,indent=2)+'\n')
for cycle in range(3):
    for operation,fixture in [('acknowledge','none'),('drain','none'),('advance','none'),('advance','mixed'),('advance','all')]:
        for version in (versions[:2] if cycle%2==0 else list(reversed(versions[:2]))):
            label=f'bench-{operation}-{fixture}-{cycle}-{version[0]}'
            run(label,cmd(version,'bench',root/'inputs'/(fixture+'.mailbox'),operation,1000,5,300))
summary={}
for operation,fixture in [('acknowledge','none'),('drain','none'),('advance','none'),('advance','mixed'),('advance','all')]:
    item={}
    for version in ['old','new']:
        samples=[]
        for cycle in range(3):samples.extend(json.loads((root/f'bench-{operation}-{fixture}-{cycle}-{version}.json').read_text())['samples'])
        item[version]={key:statistics.median(s[key] for s in samples) for key in ['ns_per_operation','bytes_per_operation']}
    summary[operation+'-'+fixture]=item
(root/'measurement.json').write_text(json.dumps({'method':'3 independent JVMs per operation/input/artifact; alternating old/new order; 1000 warmups, 5 rounds x 300; immutable input restoration excluded; shared host; median of round means; no disk/network/server acceptance','results':summary},indent=2)+'\n')
print(json.dumps(summary,indent=2),flush=True)
