import base64,json,re,sys
from pathlib import Path
import peer_review
root=Path(sys.argv[1]).resolve();peer_review.ROOT=root
report={label:peer_review.audit_runtime(label,True) for label in ['paper-factory','folia-factory']}
for label in ['paper-factory','folia-factory']:
 result=json.loads((root/(label+'-runtime.json')).read_text())
 key=base64.b64decode(result['peer_response_binding']['fixture_hmac_key_base64'])
 output=(root/(label+'-runtime')/result['servers']['hub_b']['log_file']).read_text()
 wire=[peer_review.packet(base64.b64decode(encoded),key) for encoded in re.findall(r'SGPEER PACKET ([A-Za-z0-9+/=]+)',output)]
 assert wire and all(p['kind']==0 and (p['source'],p['target'])==('hub_a','hub_b') for p in wire)
 collection=[p for p in wire if p['args']==['station','collect','2','2']]
 assert len(collection)>=2 and len({p['body_sha256'] for p in collection})==1
 report[label]['captured_wire_requests_hmac_verified']=len(wire)
 report[label]['collection_original_and_replay_identical']=True
# The intermediate Folia success and the Paper fixture failure remain tied to their own raw logs.
peer_review.ROOT=root/'second-runtime'
# This audit helper expects the plugin hash manifest next to its results.
original_artifacts=peer_review.ROOT/'artifacts.json'
assert original_artifacts.exists()
report['prior-folia-factory']=peer_review.audit_runtime('folia-factory',True)
failed=json.loads((root/'second-runtime/paper-factory-runtime.json').read_text())
assert not failed['passed'] and 'ENOENT' in failed['error'] and 'factory-relay/outbox/' in failed['error']
assert len(failed['checks'])==4 and all(failed['checks'].values())
peer_review.audit_server_logs('paper-factory',failed)
assert all(s['exit_code']==0 and s['signal'] is None for s in failed['servers'].values())
report['preserved_outbox_capture_failure']=dict(checks_before_error=4,error_kind='ENOENT',shutdown_confirmed=True)
report['passed']=True
print(json.dumps(report,indent=2))
