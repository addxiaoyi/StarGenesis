import datetime,hashlib,json,os,subprocess,sys
from pathlib import Path
ROOT=Path('/home/add/stargenesis')
WORK=Path(__file__).resolve().parent

def run(label, command, env=None):
    record=WORK/(label+'-command.json');log=WORK/(label+'.log')
    if record.exists() or log.exists():raise FileExistsError(label)
    info={'command':[str(x) for x in command],'cwd':str(ROOT),'started_utc':datetime.datetime.now(datetime.timezone.utc).isoformat()}
    if env is not None:info['environment']={key:env[key] for key in ['JAVA_HOME','SGDESIGN_JAVA','SGDESIGN_VALIDATOR_JAR'] if key in env}
    with log.open('x') as output:
        p=subprocess.Popen(command,cwd=ROOT,env=env,stdout=output,stderr=subprocess.STDOUT);info['pid']=p.pid
        record.write_text(json.dumps(info,indent=2)+'\n');info['exit_code']=p.wait()
    info['finished_utc']=datetime.datetime.now(datetime.timezone.utc).isoformat()
    record.write_text(json.dumps(info,indent=2)+'\n');print(label,info['exit_code'],flush=True)
    if info['exit_code']:raise SystemExit(info['exit_code'])

if __name__=='__main__':run(sys.argv[1],sys.argv[2:])
