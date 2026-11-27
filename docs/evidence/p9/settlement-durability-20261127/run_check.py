from pathlib import Path
from datetime import datetime, timezone
import hashlib, json, os, shutil, subprocess, sys

work=Path(__file__).resolve().parent
plan=json.loads((work/'plan.json').read_text())
for name in sys.argv[1:]:
    command=plan['tasks'][name]
    record={'name':name,'command':command,'coordinator_pid':os.getpid(),
            'started_at':datetime.now(timezone.utc).isoformat(),'exit_code':None}
    path=work/f'{name}-worker.json'
    assert not path.exists(),path
    script=Path(command[1]);frozen=work/f'{name}-{script.name}'
    shutil.copy2(script,frozen)
    record['script_sha256']=hashlib.sha256(script.read_bytes()).hexdigest()
    with (work/f'{name}-worker.log').open('x') as output:
        child=subprocess.Popen(command,stdout=output,stderr=subprocess.STDOUT)
        record['worker_pid']=child.pid
        path.write_text(json.dumps(record,indent=2)+'\n')
        print(json.dumps({'name':name,'worker_pid':child.pid}),flush=True)
        record['exit_code']=child.wait()
    record['finished_at']=datetime.now(timezone.utc).isoformat()
    path.write_text(json.dumps(record,indent=2)+'\n')
    print(json.dumps({'name':name,'exit_code':record['exit_code']}),flush=True)
    if record['exit_code']:sys.exit(record['exit_code'])
