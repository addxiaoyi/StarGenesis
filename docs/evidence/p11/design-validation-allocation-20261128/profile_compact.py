import gzip,hashlib,json
from run import WORK
source=WORK/'profile-export.log'
raw=json.loads(source.read_text())
events=[]
for event in raw['recording']['events']:
 v=event['values'];frames=v.get('stackTrace',{}).get('frames',[]) if v.get('stackTrace') else []
 events.append({'weight':v['weight'],'class':v['objectClass']['name'],
     'stack':[f['method']['type']['name']+'.'+f['method']['name'] for f in frames]})
result={'source_sha256':hashlib.sha256(source.read_bytes()).hexdigest(),'jfr_sha256':hashlib.sha256((WORK/'baseline/profile.jfr').read_bytes()).hexdigest(),'events':events}
with (WORK/'allocation-samples.json').open('x') as output:json.dump(result,output,separators=(',',':'));output.write('\n')
# Keep the complete export as well as a small readable projection.
with source.open('rb') as original,(WORK/'profile-export.json.gz').open('xb') as target:
 with gzip.GzipFile(fileobj=target,mode='wb',mtime=0) as zipped:
  while block:=original.read(1048576):zipped.write(block)
print(len(events),'allocation samples projected; complete export compressed')
