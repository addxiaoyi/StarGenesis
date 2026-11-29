"""Offline audit: authenticated time bounds, old failure, durable receipt and real proxy ACK."""
import base64,hashlib,json,sys,tarfile,xml.etree.ElementTree as ET
from pathlib import Path

sys.dont_write_bytecode=True
base=Path(sys.argv[1]).resolve()
read=lambda name:json.loads((base/name).read_text())
sha=lambda raw:hashlib.sha256(raw).hexdigest()
manifest=read('manifest.json')
assert set(manifest)=={str(p.relative_to(base)) for p in base.rglob('*') if p.is_file()}-{'manifest.json'}
for name,digest in manifest.items():
    path=base/name
    assert path.resolve().is_relative_to(base) and not path.is_symlink() and sha(path.read_bytes())==digest
with tarfile.open(base/'candidate-source.tar.gz') as archive:
    members=[m for m in archive.getmembers() if m.isfile()]
    assert len(members)==401
    assert {m.name:sha(archive.extractfile(m).read()) for m in members}==read('source-hashes.json')
tests={}
for label in ['java21','java25']:
    with tarfile.open(base/(label+'-reports.tar.gz')) as archive:
        suites=[ET.fromstring(archive.extractfile(m).read()) for m in archive.getmembers()
                if m.isfile() and Path(m.name).name.startswith('TEST-') and m.name.endswith('.xml')]
    counts={key:sum(int(s.get(key,0)) for s in suites) for key in ['tests','failures','errors','skipped']}
    counts['suites']=len(suites)
    assert counts==read(label+'-build.json')['junit']==dict(tests=1499,failures=0,errors=0,skipped=0,suites=144)
    assert read(label+'-verify-command.json')['exit_code']==read(label+'-probe-command.json')['exit_code']==0
    tests[label]=counts
probes={label:[json.loads(line) for line in (base/(label+'-probe.log')).read_text().splitlines()]
        for label in ['baseline','java21','java25']}
assert probes['java21']==probes['java25']
offsets=[-120001,-120000,-119999,-30001,-30000,-1,0,1,29999,30000,30001]
for label,rows in probes.items():
    assert [r['offset'] for r in rows]==offsets
    for row in rows:
        authenticated=-120000<row['offset']<=30000
        committed=authenticated and (label!='baseline' or row['offset']<=0)
        assert row['decoded']==authenticated
        assert row['committed']==row['recovered']==row['replayed']==committed
        assert bool(row['error']) != committed
changed=[a['offset'] for a,b in zip(probes['baseline'],probes['java21']) if a!=b]
assert changed==[1,29999,30000]
comparison=read('artifact-comparison.json')['java21']
assert not comparison['added'] and not comparison['removed']
assert set(comparison['changed'])=={'dev/stargenesis/paper/ProtocolInboxCheckpoint.class',
    'dev/stargenesis/paper/ProtocolInboxCheckpoint$MessageIdentity.class'}
assert (base/'baseline-inner.log').read_bytes()==(base/'java21-inner.log').read_bytes()
sys.path.insert(0,str(base))
from protocol_review import checkpoint,packet,inbox
runtime={}
for label in ['baseline','paper','folia']:
    result=read(label+'-runtime.json');directory=base/(label+'-runtime');fixture=result['protocol_clock_skew']
    expected_jar=read('baseline.json' if label=='baseline' else 'java21-build.json')['plugin_sha256']
    assert result['plugin_jar_sha256']==expected_jar
    assert result['benchmark_script_sha256']==sha((base/'runtime-scripts/protocol_proxy_smoke.mjs').read_bytes())
    assert result['protocol_clock_skew_scenario_sha256']==sha((base/'runtime-scripts/protocol_clock_skew_scenario.mjs').read_bytes())
    decoded=packet(base64.b64decode(fixture['packet_base64'],validate=True))
    assert decoded['message_id']==fixture['message_id'] and decoded['packet_sha256']==fixture['packet_sha256']
    assert read('hmac-checks.json')[label]==dict(packet_sha256=decoded['packet_sha256'],hmac_verified=True,matching_peer_keys=True)
    assert decoded['sender']==fixture['sender'] and decoded['recipient']==fixture['owner']
    assert decoded['payload']=='8:sequence=2:88'
    assert decoded['created']==fixture['created_at_ms']==fixture['injected_at_ms']+20000
    assert decoded['expires']==fixture['expires_at_ms']==decoded['created']+120000
    assert fixture['injected_at_ms']<=fixture['ack_observed_at_ms']<decoded['created']
    snapshots={}
    for name,row in fixture['snapshots'].items():
        raw=(directory/row['file']).read_bytes();assert sha(raw)==row['sha256']
        snapshots[name]=inbox(raw,fixture['owner'])
    before,after=snapshots['before'],snapshots['after-ack']
    assert not before['entries'] and fixture['message_id'] not in before['receipts']
    replies=[row['text'] for row in fixture['replies']]
    if label=='baseline':
        assert read(label+'-runtime-command.json')['exit_code']==1
        assert not result['passed'] and len(result['checks'])==13 and sum(result['checks'].values())==12
        assert result['checks']['protocol_clock_skew_positive_ack_before_peer_creation_time'] is False
        assert 'positive_ack_before_peer_creation_time' in result['error']
        assert before==after and len(snapshots)==2
        assert any('目标服务器拒绝了跨服协议消息' in value for value in replies)
        assert not any('跨服协议消息已写入目标收件箱' in value for value in replies)
    else:
        assert read(label+'-runtime-command.json')['exit_code']==0
        assert result['passed'] and not result.get('error') and len(result['checks'])==15 and all(result['checks'].values())
        assert len(after['entries'])==1 and len(snapshots)==4
        entry=after['entries'][0]
        assert entry['session_id']==fixture['message_id'] and entry['sender']==fixture['sender']
        assert entry['payload']==decoded['payload'] and entry['sent_at']==decoded['created'] and entry['expires_at']==decoded['expires']
        assert after['receipts'][fixture['message_id']]==decoded['expires']
        assert all(expiry>fixture['ack_observed_at_ms'] for expiry in before['receipts'].values())
        assert after['receipts']==before['receipts']|{fixture['message_id']:decoded['expires']}
        cleared,replayed=snapshots['cleared'],snapshots['replayed']
        assert not cleared['entries'] and cleared==replayed and cleared['receipts']==after['receipts']
        assert fixture['ack_observed_at_ms']<=fixture['replay_observed_at_ms']<decoded['expires']
        assert sum('跨服协议消息已写入目标收件箱' in value for value in replies)==2
        assert not any('目标服务器拒绝了跨服协议消息' in value for value in replies)
    assert set(result['servers'])=={'hub_a','hub_b','velocity'}
    for name,server in result['servers'].items():
        assert server['exit_code']==0 and server['signal'] is None
        log=(directory/server['log_file']).read_bytes();assert sha(log)==server['log_sha256']
        if name!='velocity':assert b'real-settlement=disabled' in log and b'StarGenesis stopped cleanly' in log
    records=[]
    for path in sorted(directory.glob('hub_*/plugins/StarGenesis/player-state/*/*.state')):
        row=checkpoint(path.read_bytes());assert row['owner']==path.parent.name
        if row['domain']=='protocol-chips':assert row['unlocked']==['genesis:protocol'] and row['equipped']=='genesis:protocol'
        else:
            assert row['domain']=='protocol-inbox' and not row['entries']
            assert row['receipts']==snapshots['after-ack' if label=='baseline' else 'cleared']['receipts']
        records.append(row)
    assert len(records)==3
    runtime[label]=dict(checks=len(result['checks']),passed_checks=sum(result['checks'].values()),
        final_records=len(records),snapshots=len(snapshots),seconds=result['duration_seconds'])
assert 'Tests run: 27, Failures: 0, Errors: 0, Skipped: 0' in (base/'focused.log').read_text()
assert '# pass 4' in (base/'node-helpers.log').read_text()
processes=read('processes.json');assert all(row['exited'] for row in processes)
assert all(row['exit_code']==(1 if row['record'] in ['baseline-runtime-command.json','first-archive/archive-command.json'] else 0) for row in processes)
assert "KeyError: 'exit_code'" in (base/'first-archive/archive.log').read_text()
print(json.dumps(dict(evidence_consistent=True,files=len(manifest),tests=tests,probe_cases=11,
    previously_rejected_valid_skews=changed,runtime=runtime,processes_exited=len(processes),
    scope='Receipt window agrees with authenticated 30-second clock skew; original packet lifetime and expiry retained. No performance, human, dedicated-hardware or production-economy acceptance.'),indent=2))
