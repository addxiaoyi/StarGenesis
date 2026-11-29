import json,statistics
from run import WORK
completed=sum(json.loads(p.read_text()).get('exit_code')==0 for p in WORK.glob('pair-*-command.json'))
print(f'Completed {completed}/18 independent JVMs')
for name in ['program','program-64','at-limit']:
 pairs=[]
 for pair in range(3):
  commands=[WORK/f'pair-{pair}-{name}-{label}-command.json' for label in ['baseline','java21']]
  if not all(p.exists() and json.loads(p.read_text()).get('exit_code')==0 for p in commands):continue
  pair_data={}
  for label in ['baseline','java21']:
   rows=[json.loads(line) for line in (WORK/f'pair-{pair}-{name}-{label}.log').read_text().splitlines()][1:]
   pair_data[label]={op:{k:statistics.median(r[k] for r in rows if r['operation']==op) for k in ['ns_per_op','bytes_per_op']} for op in ['load','seal','write','writeEdited']}
  pairs.append(pair_data)
 if not pairs:continue
 result={}
 for op in ['load','seal','write','writeEdited']:
  result[op]={k:round(100*(1-statistics.median(p['java21'][op][k] for p in pairs)/statistics.median(p['baseline'][op][k] for p in pairs)),2) for k in ['ns_per_op','bytes_per_op']}
 print(name,'pairs',len(pairs),'reductions_percent',json.dumps(result))
