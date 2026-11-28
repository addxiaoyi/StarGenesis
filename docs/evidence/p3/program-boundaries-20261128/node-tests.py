import subprocess,sys
from pathlib import Path
root=Path(__file__).resolve().parent
for label,jdk in [('java21','/usr/lib/jvm/java-21-openjdk-amd64'),('java25','/opt/java/zulu25')]:
 cmd=[sys.executable,str(root/'run.py'),'node-'+label,'env','SGDESIGN_JAVA='+jdk+'/bin/java','SGDESIGN_VALIDATOR_JAR='+str(root/label/'plugin.jar'),'node','--test','scripts/design_exchange_interop.test.mjs','scripts/organization_signer.test.mjs']
 code=subprocess.call(cmd)
 if code:sys.exit(code)
