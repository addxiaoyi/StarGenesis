import hashlib,json,sys
from run import ROOT,WORK,run
label=sys.argv[1]
kind='folia' if label=='folia' else 'paper'
candidate=WORK/('baseline.jar' if label=='baseline' else 'java21/plugin.jar')
info=json.loads((WORK/('baseline.json' if label=='baseline' else 'java21/build.json')).read_text())
assert hashlib.sha256(candidate.read_bytes()).hexdigest()==info['plugin_sha256']
runtime='/home/add/StarGenesis/.work/workshop-final-console-'+kind
command=['node','scripts/protocol_proxy_smoke.mjs','--kind',kind,
    '--java','/usr/lib/jvm/java-21-openjdk-amd64/bin/java','--jcmd','/usr/lib/jvm/java-21-openjdk-amd64/bin/jcmd',
    '--server-jar','/home/add/StarGenesis/.work/server-artifacts/'+kind+'-1.21.11-'+('132' if kind=='paper' else '14')+'.jar',
    '--backend-jar',runtime+'/versions/1.21.11/'+kind+'-1.21.11.jar',
    '--velocity-jar',str(ROOT/'.work/server-artifacts/velocity-3.5.1-615.jar'),
    '--runtime-directory',runtime,'--plugin-jar',str(candidate),
    '--directory',str(WORK/(label+'-runtime')),'--result',str(WORK/(label+'-runtime.json')),
    '--port',str(27410+['baseline','paper','folia'].index(label)*10),'--accept-eula','--protocol-request-binding']
if label!='baseline':command+=['--protocol-receipt-state','--protocol-clock-skew','--protocol-checkpoint-faults']
run(label+'-runtime',command,expected_exit=1 if label=='baseline' else 0)
