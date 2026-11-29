import hashlib,json
from run import ROOT,WORK,run

candidate=WORK/'java21/plugin.jar'
assert hashlib.sha256(candidate.read_bytes()).hexdigest()==json.loads((WORK/'java21/build.json').read_text())['plugin_sha256']
state=dict(lifecycle='running',completed=[])
def save(): (WORK/'runtime-state.json').write_text(json.dumps(state,indent=2)+'\n')
save()
try:
    for index,kind in enumerate(['paper','folia']):
        state['current']=kind;save()
        runtime='/home/add/StarGenesis/.work/workshop-final-console-'+kind
        command=['node','scripts/protocol_proxy_smoke.mjs','--kind',kind,
            '--java','/usr/lib/jvm/java-21-openjdk-amd64/bin/java','--jcmd','/usr/lib/jvm/java-21-openjdk-amd64/bin/jcmd',
            '--server-jar','/home/add/StarGenesis/.work/server-artifacts/'+kind+'-1.21.11-'+('132' if kind=='paper' else '14')+'.jar',
            '--backend-jar',runtime+'/versions/1.21.11/'+kind+'-1.21.11.jar',
            '--velocity-jar',str(ROOT/'.work/server-artifacts/velocity-3.5.1-615.jar'),
            '--runtime-directory',runtime,'--plugin-jar',str(candidate),
            '--directory',str(WORK/(kind+'-runtime')),'--result',str(WORK/(kind+'-runtime.json')),
            '--port',str(25810+index*10),'--accept-eula']
        run(kind+'-runtime',command)
        result=json.loads((WORK/(kind+'-runtime.json')).read_text())
        assert result['passed'] and all(result['checks'].values())
        state['completed'].append(kind);save()
    state['lifecycle']='completed';save()
except BaseException as failure:
    state.update(lifecycle='failed',error=repr(failure));save();raise
