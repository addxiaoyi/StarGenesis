import datetime,json,subprocess,sys
from run import ROOT,WORK
base=ROOT/'docs/evidence/p11/design-canonical-stream-20261129'
record=WORK/'portable-audit-command.json';log=WORK/'portable-audit.log'
assert not record.exists() and not log.exists()
command=[sys.executable,'-B',str(base/'audit_evidence.py'),str(base)]
info=dict(command=command,cwd='/',started_utc=datetime.datetime.now(datetime.timezone.utc).isoformat())
with log.open('x') as output:
 p=subprocess.Popen(command,cwd='/',stdout=output,stderr=subprocess.STDOUT);info['pid']=p.pid;record.write_text(json.dumps(info,indent=2)+'\n');info['exit_code']=p.wait()
info['finished_utc']=datetime.datetime.now(datetime.timezone.utc).isoformat();record.write_text(json.dumps(info,indent=2)+'\n')
assert info['exit_code']==0,log
result=json.loads(log.read_text());assert result['evidence_consistent']
(base.parent/(base.name+'-audit.json')).write_text(json.dumps(result,indent=2)+'\n')
print(json.dumps(result),flush=True)
