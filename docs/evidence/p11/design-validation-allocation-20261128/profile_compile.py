import collections,json
from pathlib import Path
from run import WORK
raw=json.loads((WORK/'profile-export.log').read_text())
counts=collections.Counter();weights=collections.Counter();total=0
for event in raw['recording']['events']:
 value=event['values'];weight=value['weight'];total+=weight
 frames=value.get('stackTrace',{}).get('frames',[]) if value.get('stackTrace') else []
 names=[f['method']['type']['name']+'.'+f['method']['name'] for f in frames]
 if 'java/util/regex/Pattern.compile' not in names:continue
 caller=next((n for n in names if n.startswith(('dev/stargenesis/design/Checks.','dev/stargenesis/api/design/DesignMetadata.','dev/stargenesis/api/design/DesignId.','dev/stargenesis/api/design/DesignDependency.'))),'other compilation')
 counts[caller]+=1;weights[caller]+=weight
result={'events':len(raw['recording']['events']),'total_weight':total,'compilation_samples':dict(counts),'compilation_weights':dict(weights),'compilation_weight_percent':100*sum(weights.values())/total,'scope':'Whole-process JFR allocation samples including warmup; weighted estimate, not exact allocation or retained heap.'}
with (WORK/'profile-compilation.json').open('x') as output:json.dump(result,output,indent=2);output.write('\n')
print(json.dumps(result,indent=2))
