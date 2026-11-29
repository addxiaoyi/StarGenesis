import base64,hashlib,json,re,sys
from pathlib import Path
from protocol_review import packet,acknowledgement,checkpoint
base=Path(sys.argv[1]).resolve()
sha=lambda b:hashlib.sha256(b).hexdigest()
read=lambda name:json.loads((base/name).read_text())
def check_receipt(value,p,bound=True):
 assert value['owner']==p['owner'] and value['receipts'][p['id']]==dict(expires=p['expires'],request_digest=p['request_digest'] if bound else None)

def snapshot(directory,row):
 raw=(directory/row['file']).read_bytes();assert sha(raw)==row['sha256'];return checkpoint(raw)

runtime={};wire_count=0;runtime_records=0
for label in ['paper-protocol','folia-protocol']:
 result=read(label+'-runtime.json');directory=base/(label+'-runtime')
 assert result['passed'] and all(result['checks'].values()) and not result.get('error')
 assert result['plugin_jar_sha256']==read('java21/build.json')['plugin_sha256']
 assert result['protocol_request_binding_scenario_sha256']==sha((base/'runtime-scripts/protocol_request_binding_scenario.mjs').read_bytes())
 assert result['benchmark_script_sha256']==sha((base/'second-runtime/protocol_proxy_smoke.mjs').read_bytes())
 fixture=result['protocol_player_fixture']
 assert fixture['compile_exit']==fixture['archive_exit']==0
 for name,digest in fixture['sources'].items():assert digest==sha((base/'runtime-scripts/fixtures/protocol-player-worker'/name).read_bytes())
 for name,digest in result['admission_fixture']['sources'].items():assert digest==sha((base/'runtime-scripts/fixtures/arena-input'/name).read_bytes())
 evidence=result['protocol_request_binding'];p=packet(base64.b64decode(evidence['packet_base64']))
 assert p['packet_sha256']==evidence['packet_sha256'] and p['request_digest']==evidence['request_digest']
 for key,value in evidence['original'].items():assert p[key]==value
 snaps={name:snapshot(directory,row) for name,row in evidence['snapshots'].items()}
 check_receipt(snaps['delivered'],p)
 assert len(snaps['delivered']['entries'])==1 and snaps['delivered']['entries'][0]['payload']==p['payload']
 assert not snaps['cleared']['entries'] and snaps['cleared']==snaps['cleared-replayed']==snaps['after-acks']
 check_receipt(snaps['cleared'],p)
 assert len(evidence['cases'])==8
 captured=[]
 for row in evidence['cases']:
  attempted=packet(base64.b64decode(row['packet_base64']));positive=row['label'] in ['first_delivery','cleared_original']
  assert row['packet_sha256']==attempted['packet_sha256'] and attempted['created']<=row['at_ms']<attempted['expires']
  assert positive==(attempted['request_digest']==p['request_digest'])
  wire_ack=acknowledgement(base64.b64decode(row['ack_base64']))
  assert wire_ack['id']==attempted['id'] and wire_ack['request_digest']==attempted['request_digest'] and wire_ack['accepted']==positive
  assert row['feedback_expected']==(attempted['sender']==p['sender'])
  assert row['reply']==(('跨服协议消息已写入目标收件箱。' if positive else '目标服务器拒绝了跨服协议消息。') if row['feedback_expected'] else None)
  captured.append((attempted,positive))
 assert len(evidence['acknowledgements'])==4
 for row in evidence['acknowledgements']:
  raw=base64.b64decode(row['packet_base64']);ack=acknowledgement(raw)
  assert row['retained'] and not row['replies'] and row['packet_sha256']==sha(raw)
  assert ack['id']==p['id'] and (ack['source'],ack['target'])==('hub_b','hub_a')
  assert (ack['version']==1)==row['label'].startswith('legacy')
  assert ack['request_digest']!=p['request_digest'] and ack['accepted']==row['label'].endswith('positive')
 assert evidence['final_reply']=='跨服协议消息已写入目标收件箱。' and evidence['final_reply_at_ms']<p['expires']
 legacy=packet(base64.b64decode(evidence['legacy']['packet_base64']));check_receipt(snaps['legacy-bound'],legacy)
 assert evidence['legacy']['retained'] and not evidence['legacy']['replies']
 assert snaps['legacy-unbound']==snaps['legacy-retried'] and snaps['legacy-unbound']['version']==2
 assert not snaps['legacy-unbound']['entries'] and all(r['request_digest'] is None for r in snaps['legacy-unbound']['receipts'].values())
 assert snaps['legacy-bound']==snaps['legacy-restored'] and evidence['legacy']['restored_reply']=='跨服协议消息已写入目标收件箱。'
 wire=[]
 for name,server in result['servers'].items():
  assert server['exit_code']==0 and server['signal'] is None
  log=(directory/server['log_file']).read_bytes();assert sha(log)==server['log_sha256']
  if name!='velocity':assert b'real-settlement=disabled' in log and b'StarGenesis stopped cleanly' in log
  if name=='hub_a':
   wire=[acknowledgement(base64.b64decode(encoded)) for encoded in re.findall(rb'SGPROTOCOL ACK ([A-Za-z0-9+/=]+)',log)]
 for attempted,positive in captured:
  assert any(a['id']==p['id'] and a['version']==2 and a['request_digest']==attempted['request_digest'] and a['accepted']==positive for a in wire)
 for row in evidence['acknowledgements']:assert any(a['packet_sha256']==row['packet_sha256'] for a in wire)
 wire_count+=len(wire)
 state=result['protocol_receipt_state'];original=packet(base64.b64decode(state['packet_base64']))
 state_snaps={name:{domain:snapshot(directory,row) for domain,row in pair.items()} for name,pair in state['snapshots'].items()}
 check_receipt(state_snaps['before']['inbox'],original)
 for name in ['reset','reset-replayed','equipped','permission-revoked-replayed']:assert state_snaps[name]['inbox']==state_snaps['before']['inbox']
 assert not state_snaps['before']['inbox']['entries']
 assert len(state_snaps['restored-delivered']['inbox']['entries'])==1
 assert state_snaps['restored-cleared']['inbox']['receipts']==state_snaps['restored-delivered']['inbox']['receipts']
 skew=result['protocol_clock_skew'];sp=packet(base64.b64decode(skew['packet_base64']))
 skew_snaps={name:snapshot(directory,row) for name,row in skew['snapshots'].items()}
 check_receipt(skew_snaps['after-ack'],sp);assert skew['ack_observed_at_ms']<sp['created']
 assert skew_snaps['cleared']==skew_snaps['replayed'] and not skew_snaps['cleared']['entries']
 for case in result['protocol_checkpoint_faults']['cases']:
  cp=packet(base64.b64decode(case['packet_base64']));assert cp['packet_sha256']==case['packet_sha256']
  assert not case['fixture_restored_lost_outbox'] and not any('写入目标收件箱' in t or '拒绝了跨服' in t for t in case['messages_during_fault'])
  for name,row in case['snapshots'].items():
   raw=(directory/row['file']).read_bytes();assert sha(raw)==row['sha256']
   if name=='damaged':
    try:checkpoint(raw)
    except AssertionError:pass
    else:raise AssertionError('Corrupt checkpoint accepted')
   else:checkpoint(raw)
 for path in directory.rglob('*.state'):
  if 'damaged' in path.name:continue
  checkpoint(path.read_bytes());runtime_records+=1
 runtime[label]=dict(checks=len(result['checks']),wire_acknowledgements=len(wire),seconds=result['duration_seconds'])
 hmac_result=read('hmac-checks.json')[label]
 assert hmac_result['verified'] and hmac_result['wire_acknowledgements']==len(wire)

print(json.dumps(dict(runtime=runtime,wire_acknowledgements=wire_count,runtime_records_decoded=runtime_records,passed=True),indent=2))
