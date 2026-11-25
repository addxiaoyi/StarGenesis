import argparse,hashlib,json,math,re,shutil
from datetime import datetime,timedelta
from pathlib import Path

parser=argparse.ArgumentParser()
parser.add_argument('--sequence',required=True)
parser.add_argument('--output',required=True)
args=parser.parse_args()
sequence_path=Path(args.sequence)
sequence=json.loads(sequence_path.read_text())
assert sequence['lifecycle']=='completed','Wait for the sequence to finish'
out=Path(args.output)
assert not out.exists(),'Use a new archive directory'
out.mkdir(parents=True)
sha=lambda path:hashlib.sha256(Path(path).read_bytes()).hexdigest()
def percent(values,fraction):
 return sorted(values)[max(0,math.ceil(len(values)*fraction)-1)] if values else None
def stats(values):
 return {'count':len(values),'min':min(values) if values else None,'mean':sum(values)/len(values) if values else None,'p50':percent(values,.5),'p95':percent(values,.95),'max':max(values) if values else None}
def parse_time(value):
 return datetime.fromisoformat(value.replace('Z','+00:00'))
profiles=[]
for record in sequence['profiles']:
 raw_path=Path(record['result']);raw=json.loads(raw_path.read_text())
 assert raw['lifecycle']=='completed'
 assert raw['plugin_jar_sha256']==sequence['plugin_sha256']
 prefix=f"{record['kind']}-{record['profile']}"
 shutil.copy2(raw_path,out/f'{prefix}.json')
 log=Path(raw['server_log']);shutil.copy2(log,out/f'{prefix}-server.log')
 gc_path=log.parent/'benchmark-gc.log';shutil.copy2(gc_path,out/f'{prefix}-gc.log')
 samples=raw['samples']
 fields={'tps':('tps',1),'tick':('tick_duration_p95_ms' if any(x.get('tick_duration_p95_ms') is not None for x in samples) else 'tick_duration_mean_ms',1),
 'available':('available_memory_bytes',2**20),'rss':('rss_bytes',2**20),'heap':('heap_used_bytes',2**20)}
 values={name:[x[key]/divisor for x in samples if isinstance(x.get(key),(int,float)) and math.isfinite(x[key])] for name,(key,divisor) in fields.items()}
 statistics={name:stats(numbers) for name,numbers in values.items()}
 minimum_samples=max(1,math.ceil(math.floor(raw['requested_duration_seconds']/raw['sample_interval_seconds'])*.8))
 minimum_heap_samples=max(1,math.ceil(math.floor(raw['requested_duration_seconds']/raw['memory_sample_interval_seconds'])*.8))
 checks={
 'metric_sample_coverage':all(len(values[key])>=minimum_samples for key in ['tps','tick','available','rss']),
 'heap_sample_coverage':len(values['heap'])>=minimum_heap_samples,
 'median_tps':bool(values['tps']) and percent(values['tps'],.5)>=19,
 'tick_duration_p95_ms':bool(values['tick']) and percent(values['tick'],.95)<=50,
 'available_memory_mib':bool(values['available']) and min(values['available'])>=1024,
 'rss_mib':bool(values['rss']) and max(values['rss'])<=1536,
 'heap_used_mib':bool(values['heap']) and max(values['heap'])<=480,
 }
 for key,passed in checks.items():
  assert raw['performance_gate']['checks'][key]['passed']==passed,(prefix,key)
 assert raw['performance_gate']['passed']==all(checks.values())
 checks['duration_1800_seconds']=raw['requested_duration_seconds']>=1800 and raw['measured_duration_seconds']>=raw['requested_duration_seconds']
 checks['normal_server_exit']=raw['server_exit']['code']==0
 checks['cleanup_succeeded']=not raw['cleanup_errors'] and not raw.get('error')
 checks['full_factory_workload']=raw['workload']['connected_clients']==4 and raw['workload']['simulated_ticks']==72000 and raw['workload']['advance_commands']==720 and raw['workload']['status_commands']>=3500
 checks['owned_jvm_exited']=not Path(f"/proc/{raw['server_process']['pid']}").exists()
 begin=parse_time(raw['benchmark_started_at']);end=begin+timedelta(seconds=raw['measured_duration_seconds'])
 events=[]
 for line in gc_path.read_text().splitlines():
  match=re.match(r'^\[([^]]+)\].*?GC\((\d+)\) (Pause (?:Young|Full).*?) (\d+)M->(\d+)M\((\d+)M\) ([\d.]+)ms$',line)
  if not match:continue
  when=parse_time(match[1])
  if not begin<=when<=end:continue
  events.append({'gc_id':int(match[2]),'elapsed_seconds':round((when-begin).total_seconds(),3),'type':match[3],
   'before_mib_rounded':int(match[4]),'after_mib_rounded':int(match[5]),'capacity_mib_rounded':int(match[6]),'pause_ms':float(match[7])})
 gc={'scope':'Measured workload only. HotSpot pre/post collection MiB values are rounded supplemental observations; the gate uses periodic jcmd heap samples.',
  'collection_count':len(events),'full_collection_count':sum('Pause Full' in event['type'] for event in events),
  'maximum_before_collection_mib_rounded':max((event['before_mib_rounded'] for event in events),default=None),
  'pre_collection_peak_at_most_480_mib':bool(events) and max(event['before_mib_rounded'] for event in events)<=480,
  'after_collection_mib_rounded':stats([event['after_mib_rounded'] for event in events]),
  'young_or_full_pause_ms':stats([event['pause_ms'] for event in events]),'events':events}
 (out/f'{prefix}-gc-review.json').write_text(json.dumps(gc,indent=2)+'\n')
 profiles.append({'kind':record['kind'],'profile':record['profile'],'recorded_passed':raw['passed'],'audit_passed':all(checks.values()),
  'all_observed_heap_at_most_480_mib':checks['heap_used_mib'] and gc['pre_collection_peak_at_most_480_mib'],
  'checks':checks,'statistics':statistics,'measured_duration_seconds':raw['measured_duration_seconds'],'plugin_sha256':raw['plugin_jar_sha256'],
  'jvm_arguments':raw['jvm_arguments'],'workload':raw['workload'],'gc_summary':{k:v for k,v in gc.items() if k!='events'},
  'sample_file':f'{prefix}.json'})
shutil.copy2(sequence_path,out/'sequence.json')
shutil.copy2(__file__,out/'audit-script.py')
shutil.copy2('/home/add/stargenesis/.work/p11-protocol-tasks-tools/server_benchmark.mjs',out/'benchmark-script.mjs')
for record in sequence['profiles']:
 raw=json.loads(Path(record['result']).read_text())
 assert sha(out/'benchmark-script.mjs')==raw['benchmark_script_sha256']
report={'scope':'Sequential 30-minute runs on the shared local host. Independent Python recomputation from the raw samples; no isolated-hardware or human acceptance.',
 'plugin_sha256':sequence['plugin_sha256'],'profiles':profiles}
(out/'independent-audit.json').write_text(json.dumps(report,indent=2)+'\n')
try:
 import matplotlib
 matplotlib.use('Agg')
 import matplotlib.pyplot as plt
 fig,axes=plt.subplots(len(profiles),1,figsize=(10,3.1*len(profiles)),squeeze=False,sharex=True)
 for ax,profile in zip(axes[:,0],profiles):
  raw=json.loads((out/profile['sample_file']).read_text());s=[v for v in raw['samples'] if v.get('heap_used_bytes') is not None]
  prefix=f"{profile['kind']}-{profile['profile']}"
  events=json.loads((out/f'{prefix}-gc-review.json').read_text())['events']
  ax.plot([v['elapsed_seconds']/60 for v in s],[v['heap_used_bytes']/2**20 for v in s],'.-',label='Sampled JVM heap',color='#1769aa')
  if events:ax.scatter([v['elapsed_seconds']/60 for v in events],[v['before_mib_rounded'] for v in events],s=9,alpha=.4,label='Before GC (rounded)',color='#777777')
  ax.axhline(480,color='#b52b35',linestyle='--',label='480 MiB sample gate')
  ax.set_title(f"{profile['kind'].title()} / {profile['profile']} / recorded gate {'passed' if profile['recorded_passed'] else 'failed'}",loc='left')
  ax.set_ylabel('Heap (MiB)');ax.grid(alpha=.2);ax.legend(loc='lower right',fontsize=8)
 axes[-1,0].set_xlabel('Elapsed workload (minutes)')
 fig.suptitle('Shared host, sequential runs — not an isolated hardware comparison',fontsize=11)
 fig.tight_layout();fig.savefig(out/'heap-observations.svg');fig.savefig(out/'heap-observations.png',dpi=150);plt.close(fig)
except ImportError:
 report['plot']='matplotlib unavailable; raw samples and independent audit retained'
 (out/'independent-audit.json').write_text(json.dumps(report,indent=2)+'\n')
files=[{'path':str(p),'sha256':sha(p),'bytes':p.stat().st_size} for p in sorted(out.iterdir()) if p.is_file()]
report['files']=files
out.with_suffix('.json').write_text(json.dumps(report,indent=2)+'\n')
print(json.dumps({'archive':str(out),'profiles':[(x['kind'],x['profile'],x['audit_passed']) for x in profiles],'files':len(files)},indent=2))
