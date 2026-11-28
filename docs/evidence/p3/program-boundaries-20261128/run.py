import sys,subprocess,datetime,json
from pathlib import Path
root=Path(__file__).resolve().parent
label=sys.argv[1]; cmd=sys.argv[2:]
record={'command':cmd,'started_utc':datetime.datetime.now(datetime.timezone.utc).isoformat()}
with (root/(label+'.log')).open('w') as log:
 p=subprocess.Popen(cmd,stdout=log,stderr=subprocess.STDOUT);record['pid']=p.pid;record['exit_code']=p.wait()
record['finished_utc']=datetime.datetime.now(datetime.timezone.utc).isoformat()
(root/(label+'-command.json')).write_text(json.dumps(record,indent=2)+'\n')
print(json.dumps({'label':label,**record}),flush=True)
sys.exit(record['exit_code'])
