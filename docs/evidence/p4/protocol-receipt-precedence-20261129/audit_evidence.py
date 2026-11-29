"""Portable audit of receipt precedence, exact stored state and real proxy outcomes."""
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
    files=[m for m in archive.getmembers() if m.isfile()]
    assert len(files)==401
    assert {m.name:sha(archive.extractfile(m).read()) for m in files}==read('source-hashes.json')
tests={}
for label in ['java21','java25']:
    with tarfile.open(base/(label+'-reports.tar.gz')) as archive:
        suites=[ET.fromstring(archive.extractfile(m).read()) for m in archive.getmembers()
                if m.isfile() and Path(m.name).name.startswith('TEST-') and m.name.endswith('.xml')]
    counts={key:sum(int(s.get(key,0)) for s in suites) for key in ['tests','failures','errors','skipped']}
    counts['suites']=len(suites)
    assert counts==read(label+'-build.json')['junit']==dict(tests=1505,failures=0,errors=0,skipped=0,suites=144)
    tests[label]=counts
baseline=ET.parse(base/'baseline-regression.xml').getroot()
assert {key:int(baseline.get(key)) for key in ['tests','failures','errors','skipped']}==dict(tests=14,failures=4,errors=0,skipped=0)
assert 'Tests run: 30, Failures: 0, Errors: 0, Skipped: 0' in (base/'focused.log').read_text()
assert '# pass 4' in (base/'node-helpers.log').read_text()
inners=['Connection','ExpiredRelay','InboxRejectedException','ChipChange']
expected=['dev/stargenesis/paper/ProtocolPlayerStore.class']+['dev/stargenesis/paper/ProtocolPlayerStore$'+n+'.class' for n in inners]
assert read('artifact-comparison.json')['java21']==dict(changed=sorted(expected),added=[],removed=[])
for inner in inners:
    assert (base/('baseline-inner-'+inner+'.log')).read_bytes()==(base/('java21-inner-'+inner+'.log')).read_bytes()
sys.path.insert(0,str(base))
from protocol_review import checkpoint,packet
probes={label:[json.loads(line) for line in (base/(label+'-probe.log')).read_text().splitlines()]
        for label in ['baseline','java21','java25']}
assert probes['java21']==probes['java25']
names=['first','equipped-replay','reset-replay','denied-replay','damaged-chip-replay','damaged-inbox-denied',
       'denied-new','expired-replay','expired-admission']
old_ack=[True,True,False,False,None,False,False,None,None]
new_ack=[True,True,True,True,True,None,False,None,None]
old_barriers=[4,2,1,0,0,0,0,0,0];new_barriers=[4,1,1,1,1,0,1,0,0]
probe_records=0;damaged_records=0
for label,rows in probes.items():
    assert [row['case'] for row in rows]==names
    assert [row['ack'] for row in rows]==(old_ack if label=='baseline' else new_ack)
    assert [row['barriers'] for row in rows]==(old_barriers if label=='baseline' else new_barriers)
    assert [row['writes'] for row in rows]==[1,0,0,0,0,0,0,0,0]
    assert [row['inbox_unchanged'] for row in rows]==[False,True,True,True,True,True,True,True,True]
    assert all(row['chip_unchanged'] for row in rows)
    for row in rows:
        paths=list((base/(label+'-probe-records')/row['case']).rglob('*.state'));assert len(paths)==2
        for path in paths:
            raw=path.read_bytes();domain=path.stem
            baseline_path=base/'baseline-probe-records'/path.relative_to(base/(label+'-probe-records'))
            assert raw==baseline_path.read_bytes()
            if domain=='protocol-inbox':assert sha(raw)==row['inbox_sha256']
            damaged=(domain=='protocol-chips' and row['case']=='damaged-chip-replay'
                     or domain=='protocol-inbox' and row['case']=='damaged-inbox-denied')
            if damaged:assert raw==bytes([1]);damaged_records+=1;continue
            decoded=checkpoint(raw);probe_records+=1
            assert decoded['owner']=='00000000-0000-0000-0000-000000000001'
            if domain=='protocol-inbox':
                assert len(decoded['entries'])==(1 if row['case']=='first' else 0)
                assert decoded['receipts']==({} if row['case']=='denied-new' else {'00000000-0000-0000-0000-000000000003':121000})
                if decoded['entries']:
                    entry=decoded['entries'][0]
                    assert entry['payload']=='8:sequence=1:7' and entry['sent_at']==1000 and entry['expires_at']==121000
            else:
                assert decoded['equipped']==('' if row['case']=='reset-replay' else 'genesis:protocol')
runtime={}
for label in ['baseline','paper','folia']:
    result=read(label+'-runtime.json');directory=base/(label+'-runtime');evidence=result['protocol_receipt_state']
    assert len(result['checks'])==20 and not result.get('error')
    failed=[name for name,passed in result['checks'].items() if not passed]
    assert failed==(['protocol_receipt_state_reset_keeps_successful_result',
                     'protocol_receipt_state_permission-revoked_keeps_successful_result'] if label=='baseline' else [])
    assert result['passed']==(label!='baseline')
    assert result['plugin_jar_sha256']==read('baseline.json' if label=='baseline' else 'java21-build.json')['plugin_sha256']
    assert result['benchmark_script_sha256']==sha((base/'runtime-scripts/protocol_proxy_smoke.mjs').read_bytes())
    assert result['protocol_receipt_state_scenario_sha256']==sha((base/'runtime-scripts/protocol_receipt_state_scenario.mjs').read_bytes())
    fixture=result['protocol_player_fixture']
    assert fixture['compile_exit']==fixture['archive_exit']==0
    for name,digest in fixture['sources'].items():assert digest==sha((base/'runtime-scripts/fixtures/protocol-player-worker'/name).read_bytes())
    decoded=packet(base64.b64decode(evidence['packet_base64'],validate=True))
    assert decoded['message_id']==evidence['message_id'] and decoded['recipient']==evidence['owner']
    assert decoded['payload']=='8:sequence=2:43' and decoded['packet_sha256']==evidence['packet_sha256']
    assert read('hmac-checks.json')[label]==dict(packet_sha256=decoded['packet_sha256'],hmac_verified=True,matching_peer_keys=True)
    assert len(evidence['cases'])==5
    expected_cases=[('reset','replay',None),('reset','new',92),('permission-revoked','replay',None),
                    ('permission-revoked','new',93),('restored','new',94)]
    for row,expected_case in zip(evidence['cases'],expected_cases):
        assert (row['label'],row['type'],row.get('sequence'))==expected_case
        positive=(row['type']=='replay' and label!='baseline') or row['label']=='restored'
        assert row['reply']==('跨服协议消息已写入目标收件箱。' if positive else '目标服务器拒绝了跨服协议消息。')
        assert decoded['created']<=row['at_ms']<decoded['expires']
    snapshots={}
    for name,pair in evidence['snapshots'].items():
        snapshots[name]={}
        for domain,record in pair.items():
            raw=(directory/record['file']).read_bytes();assert sha(raw)==record['sha256']
            parsed=checkpoint(raw);assert parsed['owner']==evidence['owner']
            snapshots[name][domain]=parsed
    assert set(snapshots)=={'before','reset','reset-replayed','equipped','permission-revoked-replayed','restored-delivered','restored-cleared'}
    original=snapshots['before']['inbox']
    assert not original['entries'] and len(original['receipts'])==2
    assert original['receipts'][decoded['message_id']]==decoded['expires']
    for name in ['reset','reset-replayed','equipped','permission-revoked-replayed']:
        assert snapshots[name]['inbox']==original
    assert snapshots['reset']['chips']==snapshots['reset-replayed']['chips']
    assert snapshots['reset']['chips']['unlocked']==[] and snapshots['reset']['chips']['equipped']==''
    equipped=snapshots['before']['chips']
    assert equipped['unlocked']==['genesis:protocol'] and equipped['equipped']=='genesis:protocol'
    for name in ['equipped','permission-revoked-replayed','restored-delivered','restored-cleared']:
        assert snapshots[name]['chips']==equipped
    restored=snapshots['restored-delivered']['inbox'];cleared=snapshots['restored-cleared']['inbox']
    assert len(restored['entries'])==1 and restored['entries'][0]['payload']=='8:sequence=2:94'
    assert len(restored['receipts'])==3 and original['receipts'].items()<=restored['receipts'].items()
    assert not cleared['entries'] and cleared['receipts']==restored['receipts']
    assert set(result['servers'])=={'hub_a','hub_b','velocity'}
    for name,server in result['servers'].items():
        assert server['exit_code']==0 and server['signal'] is None
        log=(directory/server['log_file']).read_bytes();assert sha(log)==server['log_sha256']
        if name!='velocity':assert b'real-settlement=disabled' in log and b'StarGenesis stopped cleanly' in log
        if name=='hub_b':
            for allowed in ['true','false']:assert ('SGPLAYERWORKER PERMISSION '+evidence['owner']+'='+allowed).encode() in log
    paths=list(directory.glob('hub_*/plugins/StarGenesis/player-state/*/*.state'));assert len(paths)==3
    for path in paths:
        row=checkpoint(path.read_bytes());assert row['owner']==path.parent.name
        if row['domain']=='protocol-inbox':assert row==cleared
        else:assert row['unlocked']==['genesis:protocol'] and row['equipped']=='genesis:protocol'
    runtime[label]=dict(checks=20,passed_checks=20-len(failed),final_records=3,snapshots=14,seconds=result['duration_seconds'])
first=read('first-runtime-port/baseline-runtime.json')
assert not first['passed'] and not first['servers'] and 'Proxy test port 25870 is already in use' in first['error']
processes=read('processes.json')
for row in processes:
    assert row['exited'] and row['exit_code']==(1 if row['record'] in ['baseline-runtime-command.json',
        'baseline-regression-command.json','first-runtime-port/baseline-runtime-command.json'] else 0)
print(json.dumps(dict(evidence_consistent=True,files=len(manifest),tests=tests,baseline_regression_tests=14,
    baseline_regression_failures=4,packaged_cases_per_artifact=9,probe_records_decoded=probe_records,
    damaged_probe_records_retained=damaged_records,runtime=runtime,processes_exited=len(processes),
    scope='Durable success survives eligibility changes; new deliveries still require permission/chip, inbox failures stay indeterminate, expiry unchanged. One inbox recovery read per confirmed retry; no latency/throughput/heap/human acceptance claim.'),indent=2))
