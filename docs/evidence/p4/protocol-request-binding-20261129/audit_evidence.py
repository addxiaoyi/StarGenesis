import base64,hashlib,json,re,sys,tarfile,xml.etree.ElementTree as ET
from pathlib import Path
base=Path(sys.argv[1]).resolve();sys.path.insert(0,str(base))
from protocol_review import packet,acknowledgement,checkpoint
sha=lambda b:hashlib.sha256(b).hexdigest()
read=lambda n:json.loads((base/n).read_text())
manifest=read('manifest.json')
actual={str(p.relative_to(base)) for p in base.rglob('*') if p.is_file() and p.name!='manifest.json'}
assert actual==set(manifest)
for name,digest in manifest.items():
 p=base/name;assert p.resolve().is_relative_to(base) and not p.is_symlink() and sha(p.read_bytes())==digest,name
with tarfile.open(base/'candidate-source.tar.gz') as archive:
 sources={m.name:sha(archive.extractfile(m).read()) for m in archive.getmembers() if m.isfile()}
assert sources==read('source-hashes.json') and len(sources)==408
assert (base/'boundaries.log').read_text().startswith('PASS:')
assert '# pass 4' in (base/'node-helpers.log').read_text()
assert 'Tests run: 134, Failures: 0, Errors: 0, Skipped: 0' in (base/'focused.log').read_text()
comparison=read('artifact-comparison.json')['java21']
assert comparison['added']==['dev/stargenesis/paper/ProtocolRelayReceipt.class','dev/stargenesis/paper/ProtocolRelayRequestDigest.class'] and not comparison['removed']
assert len(comparison['changed'])==17 and all(p.startswith('dev/stargenesis/paper/Protocol') for p in comparison['changed'])
counts={}
for label in ['java21','java25']:
 with tarfile.open(base/(label+'-reports.tar.gz')) as archive:
  suites=[ET.fromstring(archive.extractfile(m).read()) for m in archive.getmembers() if m.isfile() and Path(m.name).name.startswith('TEST-') and m.name.endswith('.xml')]
 count={key:sum(int(s.get(key,0)) for s in suites) for key in ['tests','failures','errors','skipped']};count['suites']=len(suites)
 assert count==read(label+'-build.json')['junit']==dict(tests=1544,failures=0,errors=0,skipped=0,suites=147)
 counts[label]=count
regression=ET.parse(base/'baseline-regression.xml').getroot()
assert int(regression.get('tests'))==int(regression.get('failures'))==1 and int(regression.get('errors'))==0
assert 'expected: <[true, false]> but was: <[true, true]>' in (base/'baseline-regression.xml').read_text()
probe={label:[json.loads(line) for line in (base/(label+'-probe.log')).read_text().splitlines()] for label in ['baseline','java21','java25']}
assert probe['java21']==probe['java25']
probe_records=0
for label,rows in probe.items():
 assert len(rows)==13
 assert [r['ack'] for r in rows]==[True,True,True,True,True,None,False,None,None]+([True,True,True,True] if label=='baseline' else [False,False,False,None])
 assert [r['barriers'] for r in rows]==[4,1,1,1,1,0,1,0,0,1,1,1,1]
 assert [r['writes'] for r in rows]==[1]+[0]*12
 assert [r['inbox_unchanged'] for r in rows]==[False]+[True]*12 and all(r['chip_unchanged'] for r in rows)
 for row in rows:
  directory=base/(label+'-probe-records')/row['case']
  original=packet((directory/'original.packet').read_bytes(),bytes(32));attempted=packet((directory/'attempted.packet').read_bytes(),bytes(32))
  assert (directory/'original.packet').read_bytes()==(base/'baseline-probe-records'/row['case']/'original.packet').read_bytes()
  assert (directory/'attempted.packet').read_bytes()==(base/'baseline-probe-records'/row['case']/'attempted.packet').read_bytes()
  assert (original['request_digest']!=attempted['request_digest'])==row['case'].startswith('changed-')
  for p in directory.rglob('*.state'):
   raw=p.read_bytes();domain=p.stem
   if domain=='protocol-inbox':assert sha(raw)==row['inbox_sha256']
   if (domain,row['case']) in [('protocol-inbox','damaged-inbox-denied'),('protocol-chips','damaged-chip-replay')]:assert raw==b'\1';continue
   value=checkpoint(raw);probe_records+=1
   if domain=='protocol-inbox':
    assert len(value['entries'])==(1 if row['case']=='first' else 0)
    if row['case']=='denied-new':assert not value['receipts']
    else:
     assert value['receipts']=={original['id']:dict(expires=original['expires'],request_digest=None if label=='baseline' or row['case']=='legacy-replay' else original['request_digest'])}
   if row['case']=='legacy-replay':assert raw==(base/'baseline-probe-records'/row['case']/p.relative_to(directory)).read_bytes()

def check_receipt(value,p,bound=True):
 assert value['owner']==p['owner'] and value['receipts'][p['id']]==dict(expires=p['expires'],request_digest=p['request_digest'] if bound else None)

def snapshot(directory,row):
 raw=(directory/row['file']).read_bytes();assert sha(raw)==row['sha256'];return checkpoint(raw)

runtime={};wire_count=0;runtime_records=0
for label in ['paper','folia']:
 result=read(label+'-runtime.json');directory=base/(label+'-runtime')
 assert result['passed'] and all(result['checks'].values()) and not result.get('error')
 assert result['plugin_jar_sha256']==read('java21-build.json')['plugin_sha256']
 assert result['protocol_request_binding_scenario_sha256']==sha((base/'runtime-scripts/protocol_request_binding_scenario.mjs').read_bytes())
 assert result['benchmark_script_sha256']==sha((base/'runtime-scripts/protocol_proxy_smoke.mjs').read_bytes())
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
processes=read('processes.json')
assert all(r['exited'] and r['exit_code']==(1 if r['record']=='baseline-regression-command.json' or r['record'].startswith('first-runtime/') and r['record'].endswith('-command.json') else 0) for r in processes)
for label in ['paper','folia']:
 first=read('first-runtime/'+label+'-runtime.json')
 assert not first['passed'] and 'conflict_sender ACK' in first['error'] and all(first['checks'].values())
 first_evidence=first['protocol_request_binding']
 first_packet=packet(base64.b64decode(first_evidence['packet_base64']))
 first_directory=base/'first-runtime'/(label+'-runtime')
 first_log=(first_directory/first['servers']['hub_a']['log_file']).read_text()
 first_wire=[acknowledgement(base64.b64decode(s)) for s in re.findall(r'SGPROTOCOL ACK ([A-Za-z0-9+/=]+)',first_log)]
 assert len(first_evidence['cases'])==2
 assert len([a for a in first_wire if a['id']==first_packet['id'] and not a['accepted'] and a['request_digest']!=first_packet['request_digest']])==2
 assert first['protocol_request_binding_scenario_sha256']==sha((base/'first-runtime/protocol_request_binding_scenario.mjs').read_bytes())
 assert all(server['exit_code']==0 and server['signal'] is None for server in first['servers'].values())
 assert read('hmac-checks.json')['first-'+label]['verified']
print(json.dumps(dict(evidence_consistent=True,files=len(manifest),source_files=len(sources),tests=counts,
 baseline_regression_failures=1,packaged_cases_per_artifact=13,probe_records_decoded=probe_records,
 runtime=runtime,runtime_records_decoded=runtime_records,wire_acknowledgements=wire_count,processes_exited=len(processes),
 scope='Request-bound receipts and ACK v2; legacy unbound receipts remain indeterminate. Same-request retries preserve one read/zero writes. Functional checks only; no performance, human, power-loss or production settlement acceptance.'),indent=2))
