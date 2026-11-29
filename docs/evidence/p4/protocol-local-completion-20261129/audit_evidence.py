"""Portable verification of the local delivery completion regression and its exact build inputs."""
import hashlib,json,sys,tarfile,xml.etree.ElementTree as ET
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
    assert len(files)==402
    assert {m.name:sha(archive.extractfile(m).read()) for m in files}==read('source-hashes.json')
for name,digest in read('script-hashes.json').items():assert sha((base/'runtime-scripts'/name.removeprefix('scripts/')).read_bytes())==digest
counts={}
for label in ['java21','java25']:
    with tarfile.open(base/(label+'-reports.tar.gz')) as archive:
        suites=[ET.fromstring(archive.extractfile(m).read()) for m in archive.getmembers()
                if m.isfile() and Path(m.name).name.startswith('TEST-') and m.name.endswith('.xml')]
    result={key:sum(int(s.get(key,0)) for s in suites) for key in ['tests','failures','errors','skipped']};result['suites']=len(suites)
    assert result==read(label+'-build.json')['junit']==dict(tests=1511,failures=0,errors=0,skipped=0,suites=145)
    counts[label]=result
    assert read(label+'-verify-command.json')['exit_code']==0
baseline=ET.parse(base/'baseline/TEST-dev.stargenesis.paper.ProtocolLocalDeliveryTest.xml').getroot()
assert {k:int(baseline.get(k)) for k in ['tests','failures','errors']}==dict(tests=6,failures=4,errors=0)
failed={c.get('name') for c in baseline.findall('testcase') if c.find('failure') is not None}
assert failed=={'deliveryCompletionDoesNotRequireAnAvailablePlayerSchedulerOrHoldItsPermits',
    'shutdownStillAbandonsAnAdmittedDeliveryOnlyOnceWhileItsCommitFinishes',
    'committedDeliverySettlesAfterDisconnectAndClearCannotResurrectIt',
    'uncertainCommitAfterDisconnectCannotPublishSuccessOrBypassTheStorageFence'}
assert 'PlayerMenuRequests.cancel' in (base/'baseline-tests.log').read_text()
assert 'Tests run: 33, Failures: 1, Errors: 0, Skipped: 0' in (base/'focused-tests.log').read_text()
assert 'Tests run: 33, Failures: 0, Errors: 0, Skipped: 0' in (base/'focused-corrected-tests.log').read_text()
assert '# pass 4' in (base/'node-helpers.log').read_text()
for name in ['boundaries','node-helpers','node-syntax']:assert read(name+'-command.json')['exit_code']==0
classes=['PlayerStorageWorker','PlayerStorageWorker$Job','PlayerStorageWorker$Prepared','ProtocolPlayerStore',
    'ProtocolPlayerStore$ChipChange','ProtocolPlayerStore$Connection','ProtocolPlayerStore$ExpiredRelay','ProtocolPlayerStore$InboxRejectedException']
paths=sorted('dev/stargenesis/paper/'+name+'.class' for name in classes)
assert read('artifact-comparison.json')['java21']==dict(changed=paths,added=[],removed=[])
artifacts=read('artifacts.json')
for label in ['baseline','java21','java25']:
    expected=read('baseline/identity.json' if label=='baseline' else label+'-build.json')['plugin_sha256']
    assert artifacts[label]['sha256']==expected
    for name in paths:assert sha((base/'changed-classes'/label/name).read_bytes())==artifacts[label]['entries'][name]
for name in ['PlayerStorageWorker$Prepared','ProtocolPlayerStore$ChipChange','ProtocolPlayerStore$Connection',
             'ProtocolPlayerStore$ExpiredRelay','ProtocolPlayerStore$InboxRejectedException']:
    assert (base/('baseline-'+name.replace('$','-')+'.log')).read_bytes()==(base/('java21-'+name.replace('$','-')+'.log')).read_bytes()
sys.path.insert(0,str(base))
from protocol_review import checkpoint
runtime={};snapshots=0;records=0;semantic=[]
for label in ['baseline','paper','folia']:
    result=read(label+'-runtime.json');directory=base/(label+'-runtime')
    assert len(result['checks'])==7 and not result.get('error') and not result.get('cleanup_error')
    failures=[name for name,passed in result['checks'].items() if not passed]
    assert failures==(['durable_result_reaches_global_queue_without_player_completion','old_callback_cannot_resurrect_cleared_delivery'] if label=='baseline' else [])
    assert result['passed']==(label!='baseline') and result['fixture_held_player_completion']==(label=='baseline')
    assert result['script_sha256']==sha((base/'runtime-scripts/protocol_local_completion_smoke.mjs').read_bytes())
    assert result['plugin_sha256']==artifacts['baseline' if label=='baseline' else 'java21']['sha256']
    for name,digest in result['fixture']['sources'].items():assert digest==sha((base/'runtime-scripts/fixtures/protocol-local-completion'/name).read_bytes())
    assert result['committed']==dict(pending=1 if label=='baseline' else 0,flushing=label=='baseline')
    assert result['after-release']==result['final']==dict(pending=0,flushing=False)
    assert len(result['lifecycles'])==1 and result['lifecycles'][0]['exit_code']==0 and result['lifecycles'][0]['ready']
    assert (directory/'ops.json').read_text().strip()=='[]'
    assert 'allow-real-settlement: false' in (directory/'plugins/StarGenesis/config.yml').read_text()
    assert 'online-mode=false' in (directory/'server.properties').read_text()
    log=(directory/'server.log').read_text()
    assert 'SGLOCAL COMMITTED' in log and ('SGLOCAL HELD' in log)==(label=='baseline')
    assert 'real-settlement=disabled' in log and 'StarGenesis ready' in log
    assert 'Could not acknowledge persisted protocol' not in log and 'Could not persist protocol inbox' not in log
    owner,peer=result['owners'];expected={
        'initial_inbox':[1], 'committed_before_disconnect':[1,8], 'cleared_after_reconnect':[],
        'after_old_callback':[8] if label=='baseline' else [], 'new_delivery_after_reconnect':[8,9] if label=='baseline' else [9]}
    decoded={}
    for name,info in result['checkpoints'].items():
        path=directory/'checkpoints'/(name+'.state');raw=path.read_bytes();data=checkpoint(raw);snapshots+=1
        assert sha(raw)==info['sha256'] and data['owner']==info['owner']==owner and data['domain']==info['domain']
        decoded[name]=data
        if name in expected:
            assert not data['receipts']
            assert [e['payload'] for e in data['entries']]==['8:sequence=1:'+str(n) for n in expected[name]]
            assert all(e['sender']==peer and e['recipient']==owner and e['sender_name']=='SgLocalPeer'
                and e['expires_at']-e['sent_at']==1200 for e in data['entries'])
        else:assert name=='initial_chip' and data['equipped']=='genesis:protocol'
    assert len(decoded)==6
    original=decoded['committed_before_disconnect']['entries'][1]
    if label=='baseline':
        assert decoded['after_old_callback']['entries']==[original]
        assert decoded['new_delivery_after_reconnect']['entries'][0]==original
    else:
        assert (directory/'checkpoints/cleared_after_reconnect.state').read_bytes()==(directory/'checkpoints/after_old_callback.state').read_bytes()
    final_files=list((directory/'plugins/StarGenesis/player-state').rglob('*.state'));assert len(final_files)==3
    for path in final_files:
        raw=path.read_bytes();data=checkpoint(raw);records+=1
        if data['domain']=='protocol-inbox':assert raw==(directory/'checkpoints/new_delivery_after_reconnect.state').read_bytes()
        else:assert data['equipped']=='genesis:protocol' and data['unlocked']==['genesis:protocol']
    runtime[label]=dict(passed=result['passed'],checks=len(result['checks']),failed=failures,
        committed_queue=result['committed'],after_clear_payloads=[e['payload'] for e in decoded['after_old_callback']['entries']])
    if label!='baseline':
        semantic.append({name:[{k:v for k,v in e.items() if k not in ['session_id','sent_at','expires_at']} for e in data['entries']]
            for name,data in decoded.items() if 'entries' in data})
assert semantic[0]==semantic[1] # Session IDs and logical enqueue seconds are intentionally per process.
first=read('first-runtime-fixture/baseline-runtime.json')
assert first['lifecycles'][0]['exit_code']==0 and 'Timeout' in first['error']
assert 'Duplicate held callback' in (base/'first-runtime-fixture/baseline-runtime/server.log').read_text()
processes=read('processes.json');assert all(p['exited'] and p['exit_code'] in [0,1] for p in processes)
print(json.dumps(dict(passed=True,manifest_payloads=len(manifest),source_files=402,tests=counts,runtime=runtime,
    final_records=records,snapshots=snapshots,new_runtime_semantics_equal=True,
    recorded_processes_exited=len(processes),limitations=['Functional offline clients on a shared host; no measured performance or default heap gate result.',
    'First test shutdown fixture and first runtime hook failures retained, corrected without production changes.',
    'No machine power loss, real players, organization signers or production settlement acceptance.']),indent=2))
