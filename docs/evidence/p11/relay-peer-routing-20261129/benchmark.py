import hashlib,json,statistics
from pathlib import Path
from run import ROOT,WORK,run
java='/usr/lib/jvm/java-21-openjdk-amd64/bin/java'
classes=WORK/'probe-classes';classes.mkdir()
run('compile-probe',[str(Path(java).with_name('javac')),'-cp',str(WORK/'java21/plugin.jar'),'-d',str(classes),str(WORK/'RelayAuthenticationProbe.java')])
plan=[]
for round_number,order in enumerate([['original','selected'],['selected','original'],['original','selected']],1):
 for peers in [1,8,32]:
  for variant in order:
   jar=WORK/('baseline.jar' if variant=='original' else 'java21/plugin.jar')
   label=f'measure-r{round_number}-p{peers}-{variant}'
   plan.append(dict(label=label,round=round_number,peers=peers,variant=variant,jar_sha256=hashlib.sha256(jar.read_bytes()).hexdigest()))
(WORK/'benchmark-plan.json').write_text(json.dumps(plan,indent=2)+'\n')
rows=[]
for entry in plan:
 jar=WORK/('baseline.jar' if entry['variant']=='original' else 'java21/plugin.jar')
 run(entry['label'],[java,'-Xms256m','-Xmx256m','-XX:+UseG1GC','-XX:ActiveProcessorCount=2','-cp',str(classes)+':'+str(jar),
 'dev.stargenesis.paper.RelayAuthenticationProbe',entry['variant'],str(entry['peers'])])
 data=[json.loads(line) for line in (WORK/(entry['label']+'.log')).read_text().splitlines() if line.startswith('{')]
 samples=[item for item in data if item['type']=='sample'];assert len(samples)==70
 for item in samples:item['round']=entry['round']
 rows.extend(samples)
report=[]
for peers in [1,8,32]:
 for operation in sorted({r['operation'] for r in rows}):
  for rejected in [False,True]:
   groups={v:[r for r in rows if r['peers']==peers and r['operation']==operation and r['rejected']==rejected and r['variant']==v] for v in ['original','selected']}
   stats={}
   for variant,values in groups.items():
    for key,total in [('bytes','allocated_bytes'),('ns','elapsed_ns')]:
     medians=[statistics.median(r[total]/r['operations'] for r in values if r['round']==i) for i in [1,2,3]]
     stats[variant+'_'+key]=statistics.median(medians);stats[variant+'_'+key+'_rounds']=medians
   stats['bytes_reduction_pct']=100*(1-stats['selected_bytes']/stats['original_bytes'])
   stats['ns_reduction_pct']=100*(1-stats['selected_ns']/stats['original_ns'])
   report.append(dict(peers=peers,operation=operation,rejected=rejected,**stats))
(WORK/'benchmark-results.json').write_text(json.dumps(dict(samples=len(rows),jvms=len(plan),results=report),indent=2)+'\n')
print('Recorded',len(rows),'samples from',len(plan),'JVMs',flush=True)
