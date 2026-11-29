import hashlib,json,sys
from run import ROOT,WORK,run
label=sys.argv[1]
kind='folia' if label.startswith('folia') else 'paper'
domain=label.split('-')[1]
candidate=WORK/'java21/plugin.jar'
assert hashlib.sha256(candidate.read_bytes()).hexdigest()==json.loads((WORK/'java21/build.json').read_text())['plugin_sha256']
asset='/home/add/StarGenesis/.work';runtime=asset+'/workshop-final-console-'+kind
labels=['paper-protocol','folia-protocol','paper-factory','folia-factory','paper-arena','folia-arena','paper-cluster']
command=['node','scripts/protocol_proxy_smoke.mjs','--kind',kind,
 '--java','/usr/lib/jvm/java-21-openjdk-amd64/bin/java','--jcmd','/usr/lib/jvm/java-21-openjdk-amd64/bin/jcmd',
 '--server-jar',asset+'/server-artifacts/'+kind+'-1.21.11-'+('132' if kind=='paper' else '14')+'.jar',
 '--backend-jar',runtime+'/versions/1.21.11/'+kind+'-1.21.11.jar',
 '--velocity-jar',str(ROOT/'.work/server-artifacts/velocity-3.5.1-615.jar'),
 '--runtime-directory',runtime,'--plugin-jar',str(candidate),
 '--directory',str(WORK/(label+'-runtime')),'--result',str(WORK/(label+'-runtime.json')),
 '--port',str(28210+labels.index(label)*10),'--accept-eula']
if domain=='protocol':command+=['--protocol-request-binding','--protocol-receipt-state','--protocol-clock-skew','--protocol-checkpoint-faults']
elif domain=='cluster':command+=['--arena-only','--arena-cluster','--etcd',str(ROOT/'.work/etcd-tools-validated/etcd')]
else:command+=['--'+domain+'-only','--peer-response-binding']
if label=='folia-arena':command+=['--arena-authority']
run(label+'-runtime',command)
