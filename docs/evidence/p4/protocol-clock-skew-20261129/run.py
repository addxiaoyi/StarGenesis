import datetime,json,subprocess
from pathlib import Path

ROOT=Path('/home/add/stargenesis')
WORK=Path(__file__).resolve().parent

def run(label, command, env=None, expected_exit=0):
    record=WORK/(label+'-command.json')
    info=dict(command=[str(value) for value in command],cwd=str(ROOT),started_utc=datetime.datetime.now(datetime.timezone.utc).isoformat())
    with (WORK/(label+'.log')).open('x') as output:
        process=subprocess.Popen(command,cwd=ROOT,env=env,stdout=output,stderr=subprocess.STDOUT)
        info['pid']=process.pid
        with record.open('x') as handle:json.dump(info,handle,indent=2);handle.write('\n')
        info['exit_code']=process.wait()
    info['finished_utc']=datetime.datetime.now(datetime.timezone.utc).isoformat()
    record.write_text(json.dumps(info,indent=2)+'\n')
    print(label,info['exit_code'],flush=True)
    if info['exit_code'] != expected_exit:raise RuntimeError(label+' failed; see retained log')
