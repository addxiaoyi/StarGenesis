import base64,json,re
from run import WORK
from protocol_review import packet,acknowledgement
result={}
for label in ['paper','folia','first-paper','first-folia']:
 base=WORK/'first-runtime' if label.startswith('first-') else WORK
 name=label.removeprefix('first-');runtime=json.loads((base/(name+'-runtime.json')).read_text());directory=base/(name+'-runtime')
 secret=None
 for backend in ['hub_a','hub_b']:
  text=(directory/backend/'plugins/StarGenesis/config.yml').read_text();peer='hub_b' if backend=='hub_a' else 'hub_a'
  key=base64.b64decode(re.search(r'    '+peer+r': "([A-Za-z0-9+/=]+)"',text).group(1),validate=True)
  assert secret is None or key==secret;secret=key
  assert 'allow-real-settlement: false' in text
 packets=[]
 def collect(value):
  if isinstance(value,dict):
   if 'packet_base64' in value:
    raw=base64.b64decode(value['packet_base64'],validate=True)
    if int.from_bytes(raw[:4],'big')==0x53475250:packets.append(packet(raw,secret))
    else:acknowledgement(raw,secret)
   for v in value.values():collect(v)
  elif isinstance(value,list):
   for v in value:collect(v)
 collect(runtime)
 log=(directory/runtime['servers']['hub_a']['log_file']).read_text()
 wire=[acknowledgement(base64.b64decode(s,validate=True),secret) for s in re.findall(r'SGPROTOCOL ACK ([A-Za-z0-9+/=]+)',log)]
 result[label]=dict(verified=True,packet_count=len(packets),packet_hashes=sorted({p['packet_sha256'] for p in packets}),
  wire_acknowledgements=len(wire),wire_hashes=sorted({a['packet_sha256'] for a in wire}),scope='HMAC checked against matching ephemeral isolated backend keys; keys are not archived.')
(WORK/'hmac-checks.json').write_text(json.dumps(result,indent=2)+'\n')
print(json.dumps({label:{key:value for key,value in row.items() if key in ['verified','packet_count','wire_acknowledgements']} for label,row in result.items()},indent=2))
