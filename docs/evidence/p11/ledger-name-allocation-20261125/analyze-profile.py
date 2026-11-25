from pathlib import Path
import argparse,collections,csv,datetime,gzip,hashlib,io,json,subprocess
parser=argparse.ArgumentParser();parser.add_argument('prefix');args=parser.parse_args();root=Path('/home/add/stargenesis');prefix=args.prefix
raw_path=root/'.work'/f'{prefix}.json';raw=json.loads(raw_path.read_text());meta=json.loads((root/'.work'/f'{prefix}-metadata.json').read_text())
assert raw['lifecycle']=='completed' and raw['server_exit']['code']==0 and not raw.get('error') and not raw['cleanup_errors']
assert all(not Path('/proc',str(pid)).exists() for pid in [raw['worker_pid'],raw['server_process']['pid']])
recording=Path(meta['recording']);events_path=root/'.work'/f'{prefix}-full-stack-events.json';assert not events_path.exists()
with events_path.open('x') as stream:
 run=subprocess.run(['/usr/lib/jvm/java-21-openjdk-amd64/bin/jfr','print','--json','--events','jdk.ObjectAllocationSample','--stack-depth','128',str(recording)],stdout=stream,stderr=subprocess.PIPE,text=True)
assert run.returncode==0,run.stderr
start=datetime.datetime.fromisoformat(raw['benchmark_started_at'].replace('Z','+00:00'));end=start+datetime.timedelta(seconds=raw['measured_duration_seconds'])
plugin_weight=collections.Counter();plugin_count=collections.Counter();classes=collections.Counter();threads=collections.Counter();total_weight=0;plugin_total=0;truncated=0;filtered=[]
for event in json.loads(events_path.read_text())['recording']['events']:
 value=event['values'];at=datetime.datetime.fromisoformat(value['startTime'].replace('Z','+00:00'))
 if not start<=at<=end:continue
 trace=value.get('stackTrace') or {};frames=[frame['method']['type']['name'].replace('/','.')+'.'+frame['method']['name'] for frame in trace.get('frames',[])]
 first=next((name for name in frames if name.startswith('dev.stargenesis.')),'');weight=value['weight'];total_weight+=weight
 clazz=value['objectClass']['name'];thread=(value.get('eventThread') or {}).get('javaName','unknown');classes[clazz]+=weight;threads[thread]+=weight
 if first:plugin_weight[first]+=weight;plugin_count[first]+=1;plugin_total+=weight
 if trace.get('truncated'):truncated+=1
 filtered.append({'start_time':value['startTime'],'weight_bytes':weight,'object_class':clazz,'thread':thread,'first_plugin_frame':first,'stack_truncated':bool(trace.get('truncated')),'method_frames':'|'.join(frames)})
assert raw['requested_duration_seconds']==300 and raw['measured_duration_seconds']==300
assert raw['work_interval_seconds']==2 and raw['advance_steps_per_write']==100
assert filtered and raw['workload']['connected_clients']==4 and raw['workload']['simulated_ticks']==15000 and raw['workload']['advance_commands']==150
assert raw['workload']['status_commands']==600 and raw['workload']['total_client_commands']==759
output=io.StringIO();writer=csv.DictWriter(output,fieldnames=list(filtered[0]));writer.writeheader();writer.writerows(filtered)
trace_path=root/'.work'/f'{prefix}-full-stack-allocations.csv.gz';assert not trace_path.exists();trace_path.write_bytes(gzip.compress(output.getvalue().encode(),mtime=0))
sha=lambda p:hashlib.sha256(Path(p).read_bytes()).hexdigest()
report={'diagnostic_only':True,'printed_stack_depth':128,'scope':'Five-minute shared-host JFR ObjectAllocationSample profile. Startup and shutdown samples excluded. Event weights are sampling estimates, not exact allocated bytes or retained heap. No 30-minute, isolated-hardware, leak-freedom or performance acceptance.','plugin_sha256':raw['plugin_jar_sha256'],'jfr_sha256':sha(recording),'profile_sha256':meta['profile_sha256'],'result_sha256':sha(raw_path),'csv_sha256':sha(trace_path),'measurement_start':start.isoformat(),'measurement_end':end.isoformat(),'sample_count':len(filtered),'stack_truncated_samples':truncated,'sampled_weight_bytes':total_weight,'sampled_plugin_frame_weight_bytes':plugin_total,'sampled_plugin_frame_weight_fraction':plugin_total/total_weight,'ledger_name_validation_weight_bytes':plugin_weight['dev.stargenesis.sim.ConservingResourceLedger.validateName'],'plugin_frames':[{'method':method,'samples':plugin_count[method],'weight_bytes':weight} for method,weight in plugin_weight.most_common()],'top_object_classes':classes.most_common(15),'top_threads':threads.most_common(10),'workload':raw['workload'],'measured_duration_seconds':raw['measured_duration_seconds'],'sampled_heap_max_mib':raw['performance']['heap_used_mib']['max'],'recorded_periodic_gate':raw['performance_gate']['passed'],'owned_processes_confirmed_exited':[raw['worker_pid'],raw['server_process']['pid']]}
path=root/'.work'/f'{prefix}-full-stack-analysis.json';assert not path.exists();path.write_text(json.dumps(report,indent=2)+'\n')
print(json.dumps({k:report[k] for k in ['sample_count','sampled_weight_bytes','sampled_plugin_frame_weight_bytes','sampled_plugin_frame_weight_fraction','ledger_name_validation_weight_bytes','sampled_heap_max_mib']}));print('top plugin frames',report['plugin_frames'][:5])
