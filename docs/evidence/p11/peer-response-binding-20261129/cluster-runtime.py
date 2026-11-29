from run import ROOT,WORK,run
kind='paper';label='paper-cluster';asset='/home/add/StarGenesis/.work';runtime=asset+'/workshop-final-console-'+kind
run(label+'-runtime',['node','scripts/protocol_proxy_smoke.mjs','--kind',kind,
 '--java','/usr/lib/jvm/java-21-openjdk-amd64/bin/java','--jcmd','/usr/lib/jvm/java-21-openjdk-amd64/bin/jcmd',
 '--server-jar',asset+'/server-artifacts/paper-1.21.11-132.jar','--backend-jar',runtime+'/versions/1.21.11/paper-1.21.11.jar',
 '--velocity-jar',str(ROOT/'.work/server-artifacts/velocity-3.5.1-615.jar'),'--runtime-directory',runtime,
 '--plugin-jar',str(WORK/'java21/plugin.jar'),'--directory',str(WORK/(label+'-runtime')),
 '--result',str(WORK/(label+'-runtime.json')),'--port','27980','--accept-eula','--arena-only','--arena-cluster',
 '--etcd',str(ROOT/'.work/etcd-tools-validated/etcd')])
