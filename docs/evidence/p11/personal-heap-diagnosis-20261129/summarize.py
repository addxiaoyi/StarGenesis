import collections,gzip,hashlib,json,re,sys
from pathlib import Path
sys.dont_write_bytecode=True
WORK=Path(__file__).resolve().parent
sha=lambda data:hashlib.sha256(data).hexdigest()
def allocation(events):
 callers=collections.Counter();total=0;plugin=0;spawn=0
 for event in events:
  weight=event['weight'];total+=weight
  app=[m for m in event['stack'] if m.startswith('dev/stargenesis/') and not m.startswith('dev/stargenesis/internal/')]
  if app:plugin+=weight;callers[app[0]]+=weight
  if any('net/minecraft/world/level/NaturalSpawner.' in m for m in event['stack']):spawn+=weight
 return dict(events=len(events),sampled_weight_bytes=total,plugin_stack_weight_bytes=plugin,plugin_stack_weight_percent=100*plugin/total,
  natural_spawner_stack_weight_bytes=spawn,natural_spawner_stack_weight_percent=100*spawn/total,top_plugin_callers=callers.most_common(20),
  max_stack_depth=max(len(e['stack']) for e in events))
if __name__=='__main__':
 old=json.loads((WORK/'allocation-projection.json').read_text())
 with gzip.open(WORK/'previous-allocation-projection.json.gz','wt') as f:json.dump(old,f,separators=(',',':'))
 current=json.load(gzip.open(WORK/'current-allocation-projection.json.gz','rt'))
 rows=[]
 for line in (WORK/'live-histogram.log').read_text().splitlines():
  match=re.match(r'\s*(\d+):\s+(\d+)\s+(\d+)\s+(\S+)',line)
  if match:rows.append(dict(rank=int(match[1]),instances=int(match[2]),bytes=int(match[3]),class_name=match[4]))
 with gzip.open(WORK/'live-classes.json.gz','wt') as f:json.dump(rows,f,separators=(',',':'))
 raw=json.loads((WORK/'current-profile.json').read_text())
 sys.path[:0]=[str(WORK/'reviewers'),str(WORK/'tools')]
 from audit_personal_records import audit as records
 from audit_transition_fields import audit as transitions
 from audit_benchmark_evidence import audit as metrics
 persisted=records(WORK/'current-profile',raw['workload']);persisted.pop('latency_ms');persisted['document_transitions']=transitions(WORK/'current-profile')
 (WORK/'record-review.json').write_text(json.dumps(persisted,indent=2)+'\n')
 metric=metrics(raw,(WORK/'current-profile/benchmark-gc.log').read_text().splitlines(),json.loads((WORK/'plan.json').read_text())['current_plugin_sha256'])
 assert metric['evidence_consistent'],metric['issues']
 (WORK/'metric-review.json').write_text(json.dumps(metric,indent=2)+'\n')
 summary=dict(previous=allocation(old),current=allocation(current),current_jfr_sha256=sha((WORK/'current.jfr').read_bytes()),
  previous_jfr_sha256=json.loads((WORK/'plan.json').read_text())['source_sha256'],histogram_raw_sha256=sha((WORK/'live-histogram.log').read_bytes()),
  live_histogram=dict(class_rows=len(rows),instances=sum(r['instances'] for r in rows),shallow_bytes=sum(r['bytes'] for r in rows),
   plugin_named_class_shallow_bytes=sum(r['bytes'] for r in rows if 'stargenesis' in r['class_name']),top_classes=rows[:15]),
  runtime=dict(transactions=persisted['transactions'],checkpoints=persisted['checkpoints'],duration_milliseconds=raw['measured_duration_milliseconds'],periodic_peak_mib=metric['statistics']['heap_used_mib']['max'],gc_peak_mib=raw['gc_heap_gate']['maximum_before_mib_rounded'],normal_exit=raw['server_exit']['code']==0),
  limitations=['JFR allocation weight is a sampled estimate, not exact total allocation or retained memory.',
   'A histogram reports shallow object sizes, not ownership or retained graphs; arrays and collections can be referenced by the plugin.',
   'One explicit live histogram triggers full GC and perturbs heap and timing; this is not a natural performance acceptance run.',
   'One live snapshot does not prove absence of a leak. Old and current profiles are not a controlled performance comparison.',
   'No threshold, heap configuration, world setting, spawn rule or production Java change in this diagnosis.'])
 (WORK/'summary.json').write_text(json.dumps(summary,indent=2)+'\n');print(json.dumps(summary['runtime']))
