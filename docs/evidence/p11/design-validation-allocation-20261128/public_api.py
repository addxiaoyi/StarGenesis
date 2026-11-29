import hashlib,json,subprocess
from run import WORK
result={}
for name in ['DesignDependency','DesignId','DesignMetadata']:
 values={}
 for label in ['baseline','java21']:
  raw=subprocess.check_output(['/usr/lib/jvm/java-21-openjdk-amd64/bin/javap','-public','-cp',str(WORK/label/'plugin.jar'),'dev.stargenesis.api.design.'+name])
  with (WORK/(label+'-api-'+name+'.txt')).open('xb') as out:out.write(raw)
  values[label]=hashlib.sha256(raw).hexdigest()
 assert values['baseline']==values['java21'],name
 result[name]=values
with (WORK/'public-api.json').open('x') as out:json.dump(result,out,indent=2);out.write('\n')
print('Public class and member signatures unchanged for all three API records')
