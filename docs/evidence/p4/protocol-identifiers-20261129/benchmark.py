from pathlib import Path
import datetime, hashlib, json, subprocess, statistics

ROOT=Path(__file__).resolve().parents[2]
WORK=Path(__file__).resolve().parent
JAVA='/usr/lib/jvm/java-21-openjdk-amd64/bin/java'

def run(name,args):
    info={'command':args,'started':datetime.datetime.now(datetime.timezone.utc).isoformat()}
    with (WORK/(name+'.jsonl')).open('w') as out:
        proc=subprocess.Popen(args,cwd=ROOT,stdout=out,stderr=subprocess.STDOUT)
        info['pid']=proc.pid; info['exit_code']=proc.wait()
    info['finished']=datetime.datetime.now(datetime.timezone.utc).isoformat()
    (WORK/(name+'-command.json')).write_text(json.dumps(info,indent=2)+'\n')
    assert info['exit_code']==0,info

for round_ in range(1,4):
    order=['baseline','candidate'] if round_%2 else ['candidate','baseline']
    for peers in [1,8]:
        for variant in order:
            jar=WORK/('baseline' if variant=='baseline' else 'java21')/'plugin.jar'
            run(f'measure-r{round_}-p{peers}-{variant}',[JAVA,'-Xms256m','-Xmx256m','-XX:+UseG1GC','-XX:ActiveProcessorCount=2',
                '-cp',str(WORK/'probe-classes')+':'+str(jar),'dev.stargenesis.paper.ProtocolAuthenticationProbe',variant,str(peers)])
            print(round_,peers,variant,flush=True)
rows=[]
for path in sorted(WORK.glob('measure-*.jsonl')):
    for line in path.read_text().splitlines():
        record=json.loads(line)
        if record['type']=='sample':
            record.update(run=path.stem,round=int(path.stem.split('-')[1][1:]),
                          bytes_per_op=record['allocated_bytes']/record['operations'],ns_per_op=record['elapsed_ns']/record['operations'])
            rows.append(record)
assert len(rows)==840,len(rows)
summary=[]
for peers in [1,8]:
    for operation in ['protocol-in','protocol-out','ack-in','factory-in','factory-out','arena-in','arena-out']:
        for rejected in [False,True]:
            group={'peers':peers,'operation':operation,'rejected':rejected,'paired':[]}
            for round_ in range(1,4):
                paired={'round':round_}
                for variant in ['baseline','candidate']:
                    subset=[r for r in rows if (r['peers'],r['operation'],r['rejected'],r['round'],r['variant'])==(peers,operation,rejected,round_,variant)]
                    assert len(subset)==5
                    paired[variant]={key:statistics.median(r[key] for r in subset) for key in ['bytes_per_op','ns_per_op']}
                group['paired'].append(paired)
            for variant in ['baseline','candidate']:
                group[variant]={key:statistics.median(pair[variant][key] for pair in group['paired']) for key in ['bytes_per_op','ns_per_op']}
            group['reduction_percent']={key:100*(1-group['candidate'][key]/group['baseline'][key]) for key in ['bytes_per_op','ns_per_op']}
            summary.append(group)
(WORK/'benchmark-results.json').write_text(json.dumps({'samples':rows,'summary':summary},indent=2)+'\n')
