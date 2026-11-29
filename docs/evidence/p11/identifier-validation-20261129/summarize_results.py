import json,statistics
from pathlib import Path
from run import WORK

def measurement_summary(base):
 base=Path(base);read=lambda n:json.loads((base/n).read_text());plan=read('measurement-plan.json');groups={}
 for pair,order in enumerate(plan['order']):
  for case in plan['cases']:
   for label in order:
    name=f'pair-{pair}-{case}-{label}'
    assert read(name+'-command.json')['exit_code']==0
    rows=[json.loads(line) for line in (base/(name+'.log')).read_text().splitlines()];header,*samples=rows
    assert header['warmup_ms']==plan['warmup_ms'] and header['sample_ms']==plan['sample_ms'] and header['rounds']==5
    assert len(samples)==20
    if case=='program-64':assert header['input_sha256']==plan['program_sha256'] and header['lifecycle']
    operations={}
    for sample in samples:
     assert sample['iterations']>0 and sample['allocated_bytes']>=0 and sample['elapsed_ns']>0
     assert sample['bytes_per_op']==sample['allocated_bytes']/sample['iterations']
     assert sample['ns_per_op']==sample['elapsed_ns']/sample['iterations']
     operations.setdefault(sample['operation'],[]).append(sample)
    for operation,values in operations.items():
     assert [x['round'] for x in values]==list(range(5))
     groups.setdefault((case,operation),{}).setdefault(label,[]).append(dict(pair=pair,
      bytes_per_op=statistics.median(x['bytes_per_op'] for x in values),ns_per_op=statistics.median(x['ns_per_op'] for x in values)))
 result=[]
 for (case,operation),labels in sorted(groups.items()):
  assert set(labels)=={'baseline','java21'} and all(len(v)==3 for v in labels.values())
  medians={label:{metric:statistics.median(row[metric] for row in values) for metric in ['bytes_per_op','ns_per_op']} for label,values in labels.items()}
  reductions={metric:(1-medians['java21'][metric]/medians['baseline'][metric])*100 for metric in ['bytes_per_op','ns_per_op']}
  result.append(dict(case=case,operation=operation,medians=medians,reduction_percent=reductions,jvm_medians=labels))
 return dict(jvms=12,samples=240,groups=result,scope='Per-thread cumulative allocation and sample elapsed time on shared host. All samples retained; medians within each JVM, then across three JVMs per artifact. No server throughput, peak heap, or retained-memory inference.')

def runtime_summary(base):
 base=Path(base);summary={};transactions={}
 for label in ['paper-personal','folia-personal']:
  raw=json.loads((base/(label+'.json')).read_text());records=json.loads((base/(label+'-records.json')).read_text())
  assert raw['lifecycle']=='completed' and raw['server_exit']['code']==0 and not raw.get('error') and not raw.get('cleanup_errors')
  metrics=json.loads((base/(label+'-metrics.json')).read_text())
  summary[label]=dict(transactions=records['transactions'],checkpoints=records['checkpoints'],duration_milliseconds=raw['measured_duration_milliseconds'],periodic_peak_mib=metrics['statistics']['heap_used_mib']['max'],gc_peak_mib=raw['gc_heap_gate']['maximum_before_mib_rounded'],periodic_gate=raw['performance_gate']['passed'],gc_gate=raw['gc_heap_gate']['passed'],normal_exit=True)
  rows=[json.loads(line) for line in (base/label/'personal-transactions.jsonl').read_text().splitlines()]
  transactions[label]={(r['owner'],r['domain'],r['ordinal']):r['after']['sha256'] for r in rows if r['stage']=='transaction'}
 common=transactions['paper-personal'].keys()&transactions['folia-personal'].keys()
 assert common and all(transactions['paper-personal'][k]==transactions['folia-personal'][k] for k in common)
 return dict(runs=summary,common_transactions_identical=len(common))

if __name__=='__main__':
 for name,result in [('measurements',measurement_summary(WORK)),('runtime',runtime_summary(WORK))]:
  (WORK/(name+'-summary.json')).write_text(json.dumps(result,indent=2)+'\n')
  print(json.dumps({name:result}),flush=True)
