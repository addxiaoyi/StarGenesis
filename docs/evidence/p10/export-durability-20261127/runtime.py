from pathlib import Path
from datetime import datetime, timezone
import hashlib
import json
import os
import subprocess

work=Path(__file__).resolve().parent
repo=work.parents[1]
path=work/'runtime.json'
assert not path.exists()
plugin=work/'java21/plugin.jar'
sha=lambda p:hashlib.sha256(p.read_bytes()).hexdigest()
now=lambda:datetime.now(timezone.utc).isoformat()
state={'lifecycle':'running','pid':os.getpid(),'started_at':now(),'checks':[],'plugin_sha256':sha(plugin)}
def save():
    temporary=path.with_suffix('.tmp');temporary.write_text(json.dumps(state,indent=2)+'\n');temporary.replace(path)
save()
try:
    for kind in ['paper','folia']:
        for label,script in [('design','design_export_smoke.mjs'),('arena','arena_export_smoke.mjs')]:
            name=kind+'-'+label
            runtime=Path('/home/add/StarGenesis/.work')/('workshop-final-console-'+kind)
            build='132' if kind=='paper' else '14'
            command=['node',str(repo/'scripts'/script),'--kind',kind,'--java','/usr/lib/jvm/java-21-openjdk-amd64/bin/java',
                '--server-jar',f'/home/add/StarGenesis/.work/server-artifacts/{kind}-1.21.11-{build}.jar',
                '--plugin-jar',str(plugin),'--runtime-directory',str(runtime),'--directory',str(work/name),
                '--result',str(work/(name+'.json')),'--eula',str(runtime/'eula.txt')]
            row={'name':name,'command':command,'started_at':now(),'script_sha256':sha(repo/'scripts'/script)}
            state['checks'].append(row);save()
            with (work/(name+'-worker.log')).open('x') as log:
                process=subprocess.Popen(command,cwd=repo,stdout=log,stderr=subprocess.STDOUT)
                row['pid']=process.pid;save();row['exit_code']=process.wait()
            row['finished_at']=now();save()
            assert row['exit_code']==0,name
            result=json.loads((work/(name+'.json')).read_text())
            assert result['passed'] and all(result['checks'].values())
            assert result['plugin_sha256']==state['plugin_sha256']
            assert all(not Path('/proc',str(run['pid'])).exists() for run in result['lifecycles'])
            row['checks']=len(result['checks']);save()
    state.update(lifecycle='completed',passed=True,finished_at=now());save()
except BaseException as error:
    state.update(lifecycle='failed',passed=False,finished_at=now(),error=repr(error));save();raise
