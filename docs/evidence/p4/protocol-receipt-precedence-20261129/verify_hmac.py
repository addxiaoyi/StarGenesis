"""Check captured fixtures with each isolated runtime key; never export keys or configs."""
import base64,hashlib,hmac,json,re
from run import ROOT,WORK

rows={}
for label in ['baseline','paper','folia']:
    result=json.loads((WORK/(label+'-runtime.json')).read_text())
    fixture=result['protocol_receipt_state']
    source=WORK/(label+'-runtime')
    keys=[]
    for backend,peer in [('hub_a','hub_b'),('hub_b','hub_a')]:
        config=(source/backend/'plugins/StarGenesis/config.yml').read_text()
        match=re.search(r'^    '+peer+r': "([A-Za-z0-9+/=]+)"$',config,re.M)
        assert match
        keys.append(base64.b64decode(match[1],validate=True))
    assert len(keys[0])==32 and keys[0]==keys[1]
    packet=base64.b64decode(fixture['packet_base64'],validate=True)
    assert hmac.compare_digest(hmac.digest(keys[0],packet[:-32],'sha256'),packet[-32:])
    rows[label]=dict(packet_sha256=hashlib.sha256(packet).hexdigest(),hmac_verified=True,matching_peer_keys=True)
(WORK/'hmac-checks.json').write_text(json.dumps(rows,indent=2)+'\n')
print('All three signed fixtures independently authenticate with their isolated peer keys')
