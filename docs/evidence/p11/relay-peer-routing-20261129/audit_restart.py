import base64,hashlib,json,re,sys
from pathlib import Path
from peer_review import packet
from factory_review import factory
root=Path(sys.argv[1]).resolve();report={}
for label in ['paper-factory-restart','folia-factory-restart']:
 d=json.loads((root/(label+'-runtime.json')).read_text());directory=root/(label+'-runtime')
 assert d['passed'] and all(d['checks'].values()) and not d.get('error')
 assert len(d['checks'])==32
 assert d['plugin_jar_sha256']==json.loads((root/'artifacts.json').read_text())['java21']
 servers=[*d['servers'].values(),*d['intentional_restarts']]
 assert len(d['intentional_restarts'])==3
 assert [s['signal'] for s in d['intentional_restarts']]==['SIGKILL',None,None]
 for server in servers:
  raw=(directory/server['log_file']).read_bytes();assert hashlib.sha256(raw).hexdigest()==server['log_sha256']
  assert (server['exit_code'],server['signal']) in [(0,None),(None,'SIGKILL')]
 key=base64.b64decode(d['peer_response_binding']['fixture_hmac_key_base64'])
 log=(directory/d['servers']['hub_b']['log_file']).read_text()
 observed=[packet(base64.b64decode(value),key) for value in re.findall(r'SGPEER PACKET ([A-Za-z0-9+/=]+)',log)]
 assert ['advance','3','2'] in [p['args'] for p in observed]
 collected=[p for p in observed if p['args']==['station','collect','4','2']]
 assert len(collected)>=2 and len({p['body_sha256'] for p in collected})==1
 for p in observed:
  assert p['kind']==0 and p['source']=='hub_a' and p['target']=='hub_b'
 raw=(directory/'hub_b/plugins/StarGenesis/factory-v1.checkpoint').read_bytes()
 state=factory(raw);assert state['tick']==5 and state['jobs']==0
 evidence=d['factory_inaccessible_relay']
 for name in ['checkpoint','receipt','transaction','organization']:
  assert evidence[name+'_before']==evidence[name+'_after']
 report[label]=dict(checks=len(d['checks']),post_restart_wire_requests_hmac_verified=len(observed),
  replay_identical=True,final_tick=state['tick'],intentional_restarts=3,one_sigkill=True,shutdown_confirmed=True)
report['passed']=True;print(json.dumps(report,indent=2))
