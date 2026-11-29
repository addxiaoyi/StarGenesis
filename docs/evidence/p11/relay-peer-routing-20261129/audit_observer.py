"""Audit the preserved asynchronous-log observation failure without changing its result."""
import base64,hashlib,json,re,sys
from pathlib import Path
from peer_review import packet
from factory_review import factory
root=Path(sys.argv[1]).resolve()/'first-runtime'
d=json.loads((root/'paper-factory-runtime.json').read_text());e=d['peer_response_binding']
assert not d['passed'] and not d.get('error')
assert {k for k,v in d['checks'].items() if not v}=={'peer_response_binding_actual_bound_response_observed'}
key=base64.b64decode(e['fixture_hmac_key_base64']);request=packet(base64.b64decode(e['request_base64']),key)
assert request['body_sha256']==e['request_digest']
assert len(e['cases'])==4 and all(c['retained'] and not c['messages'] for c in e['cases'])
for server in d['servers'].values():
 assert server['exit_code']==0 and server['signal'] is None
 raw=(root/'paper-factory-runtime'/server['log_file']).read_bytes()
 assert hashlib.sha256(raw).hexdigest()==server['log_sha256']
log=(root/'paper-factory-runtime'/d['servers']['hub_a']['log_file']).read_text()
encoded=re.findall(r'SGPEER PACKET ([A-Za-z0-9+/=]+)',log)
wire=[packet(base64.b64decode(value),key) for value in encoded]
matched=[p for p in wire if p['id']==request['id'] and p['digest']==request['body_sha256']]
assert len(matched)==1
response=matched[0]
assert (response['source'],response['target'])==(request['target'],request['source'])
assert response['actor']==request['actor'] and response['response']==e['final_message']
assert d['checks']['peer_response_binding_valid_response_finishes_original']
assert not any(packet(base64.b64decode(value),key)['digest']==request['body_sha256'] for value in e['wire_responses'])
values=[]
for name in ['before','after']:
 item=e[name];raw=(root/'paper-factory-runtime'/item['file']).read_bytes()
 assert hashlib.sha256(raw).hexdigest()==item['sha256'];parsed=factory(raw)
 assert parsed['tick']==3 and parsed['jobs']==0;values.append(raw)
assert values[0]==values[1]
print(json.dumps(dict(passed=True,preserved_failed_check='peer_response_binding_actual_bound_response_observed',
 actual_bound_response_hmac_verified=True,unchanged_snapshots=2,recorded_checks=19,production_request_completed=True),indent=2))
