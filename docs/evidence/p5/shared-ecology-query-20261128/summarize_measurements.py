import json,statistics,sys
from pathlib import Path

def summarize(root):
 root=Path(root);result={}
 records=json.loads((root/'probe-measure-commands.json').read_text())
 assert len(records)==24 and all(record['exit_code']==0 for record in records)
 for fixture in ['starter','history']:
  result[fixture]={}
  for artifact in ['old21','new21','old25','new25']:
   rows=[]
   for repetition in range(3):
    path=root/f'measure-{fixture}-{artifact}-{repetition}.log'
    data=[json.loads(line) for line in path.read_text().splitlines()]
    assert len(data)==6
    assert data[0]['tick']==(0 if fixture=='starter' else 20)
    assert data[0]['java'].startswith('21.' if artifact.endswith('21') else '25.')
    assert [row['round'] for row in data[1:]]==list(range(5))
    assert all(row['iterations']==10000 for row in data[1:])
    rows.extend(data[1:])
   result[fixture][artifact]={'tick':data[0]['tick'],'population':data[0]['population'],'rounds':len(rows),'jvms':3,
    'median_ns_per_op':statistics.median(row['ns_per_op'] for row in rows),
    'median_bytes_per_op':statistics.median(row['bytes_per_op'] for row in rows),
    'min_ns_per_op':min(row['ns_per_op'] for row in rows),'max_ns_per_op':max(row['ns_per_op'] for row in rows)}
 return {'results':result,'jvms':24,'rounds':120,'warmup_per_jvm':30000,'iterations_per_round':10000,
  'scope':'Sequential independent JVMs on shared host; status command including authorization, UUID parsing, and response string. Admission, scheduler, filesystem setup, network and Inventory rendering are outside measurement. Median of per-round means; not whole-server or target-hardware acceptance.'}
if __name__=='__main__':print(json.dumps(summarize(Path(sys.argv[1])),indent=2))
