import json,statistics,sys
from pathlib import Path

def summarize(root):
 root=Path(root);result={}
 records=json.loads((root/'probe-measure-commands.json').read_text())
 assert len(records)==24 and all(record['exit_code']==0 for record in records)
 for count in [64,256]:
  result[str(count)]={}
  for artifact in ['old21','new21','old25','new25']:
   rows=[]
   for repetition in range(3):
    data=[json.loads(line) for line in (root/f'measure-{count}-{artifact}-{repetition}.log').read_text().splitlines()]
    assert len(data)==6 and data[0]['nodes']==count and data[0]['warmup']==500
    assert data[0]['java'].startswith('21.' if artifact.endswith('21') else '25.')
    assert [row['round'] for row in data[1:]]==list(range(5)) and all(row['iterations']==100 for row in data[1:]);rows.extend(data[1:])
   result[str(count)][artifact]={'rounds':15,'jvms':3,'median_ns_per_op':statistics.median(row['ns_per_op'] for row in rows),'median_bytes_per_op':statistics.median(row['bytes_per_op'] for row in rows),'min_ns_per_op':min(row['ns_per_op'] for row in rows),'max_ns_per_op':max(row['ns_per_op'] for row in rows)}
 return {'results':result,'jvms':24,'rounds':120,'warmup_per_jvm':500,'iterations_per_round':100,
  'scope':'Parameter edits including typed validation, undo updates and byte-budget accounting on shared host. Per-JVM preloaded history and final recovery checks are outside timing, as are checkpoint encoding, persistence, menus, and network. Sequential independent JVMs with alternating artifact order, median of round means; not whole-server or target-hardware acceptance.'}
if __name__=='__main__':print(json.dumps(summarize(sys.argv[1]),indent=2))
