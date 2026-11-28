import hashlib,json,subprocess
from pathlib import Path
from run import WORK
results={}
for suffix in ['$1','$LegacyArena','$MigrationResult']:
 disassembly={}
 for label in ['baseline','java21']:
  value=subprocess.check_output(['/usr/lib/jvm/java-21-openjdk-amd64/bin/javap','-c','-p','-cp',str(WORK/label/'plugin.jar'),'dev.stargenesis.design.DesignCodec'+suffix])
  destination=WORK/(label+'-nested-'+suffix[1:]+'.txt')
  with destination.open('xb') as out:out.write(value)
  disassembly[label]=hashlib.sha256(value).hexdigest()
 assert disassembly['baseline']==disassembly['java21'],suffix
 results[suffix]=disassembly
(WORK/'nested-bytecode.json').write_text(json.dumps(results,indent=2)+'\n')
print('All three nested-class method disassemblies are identical')
