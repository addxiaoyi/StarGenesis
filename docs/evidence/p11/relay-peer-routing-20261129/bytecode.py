import hashlib,json,subprocess
from run import ROOT,WORK
comparison=json.loads((WORK/'artifact-comparison.json').read_text());rows={}
javap='/usr/lib/jvm/java-21-openjdk-amd64/bin/javap'
for name in comparison['changed']:
 if '$' not in name:continue
 class_name=name.removesuffix('.class').replace('/','.')
 outputs=[subprocess.check_output([javap,'-classpath',str(WORK/path),'-p','-c','-s','-constants',class_name]) for path in ['baseline.jar','java21/plugin.jar']]
 assert outputs[0]==outputs[1],name
 rows[name]=hashlib.sha256(outputs[0]).hexdigest()
(WORK/'nested-bytecode.json').write_text(json.dumps(dict(unchanged_instructions=rows),indent=2)+'\n')
print('Nested class instructions and constants match:',len(rows))
