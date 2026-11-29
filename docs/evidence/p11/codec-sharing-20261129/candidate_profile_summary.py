import collections
import gzip
import hashlib
import json
from run import WORK

source = WORK / 'candidate-allocation-export.log'
raw = json.loads(source.read_text())
events = []
totals = collections.Counter()
callers = collections.Counter()
for event in raw['recording']['events']:
    value = event['values']
    stack = [frame['method']['type']['name'] + '.' + frame['method']['name']
             for frame in (value.get('stackTrace') or {}).get('frames', [])]
    weight = value['weight']
    events.append(dict(weight=weight, object_class=value['objectClass']['name'], stack=stack))
    totals['all'] += weight
    own = [name for name in stack if name.startswith('dev/stargenesis/') and '/internal/' not in name]
    if own:
        totals['plugin_stack'] += weight
        callers[own[0]] += weight
    if any(name.startswith('dev/stargenesis/design/DesignCodec.') for name in stack):
        totals['codec_stack'] += weight
        if any('/SerializerProvider._create' in name or '/DeserializerCache._create' in name
               or '/POJOPropertiesCollector.collectAll' in name for name in stack):
            totals['codec_binding_cache_construction'] += weight
    if 'dev/stargenesis/design/DesignCodec.<init>' in stack:
        totals['codec_constructor'] += weight
summary = dict(events=len(events), estimated_weight_bytes=totals,
               top_plugin_callers=callers.most_common(20),
               limitation='JFR allocation weights are sampled estimates, not exact allocation totals or timing comparisons; the 120-second recording starts after server and workload preparation.',
               export_sha256=hashlib.sha256(source.read_bytes()).hexdigest(),
               jfr_sha256=hashlib.sha256((WORK / 'candidate.jfr').read_bytes()).hexdigest())
with (WORK / 'candidate-allocation-projection.json').open('x') as output:
    json.dump(events, output, separators=(',', ':'))
with (WORK / 'candidate-profile-analysis.json').open('x') as output:
    json.dump(summary, output, indent=2); output.write('\n')
with source.open('rb') as original, (WORK / 'candidate-allocation-export.json.gz').open('xb') as target:
    with gzip.GzipFile(fileobj=target, mode='wb', mtime=0) as zipped:
        while block := original.read(1048576): zipped.write(block)
print(json.dumps(summary, indent=2))
