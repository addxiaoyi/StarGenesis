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
    assert len(files)==404
    assert {m.name:sha(archive.extractfile(m).read()) for m in files}==read('source-hashes.json')
for name,digest in read('script-hashes.json').items():assert sha((base/'runtime-scripts'/name.removeprefix('scripts/')).read_bytes())==digest
counts={}
for label in ['java21','java25']:
    with tarfile.open(base/(label+'-reports.tar.gz')) as archive:
        suites=[ET.fromstring(archive.extractfile(m).read()) for m in archive.getmembers()
                if m.isfile() and Path(m.name).name.startswith('TEST-') and m.name.endswith('.xml')]
    result={key:sum(int(s.get(key,0)) for s in suites) for key in ['tests','failures','errors','skipped']};result['suites']=len(suites)
    assert result==read(label+'-build.json')['junit']==dict(tests=1523,failures=0,errors=0,skipped=0,suites=146)
    counts[label]=result
    assert read(label+'-verify-command.json')['exit_code']==0
assert 'Tests run: 7, Failures: 0, Errors: 0, Skipped: 0' in (base/'focused-tests.log').read_text()
assert 'Tests run: 45, Failures: 0, Errors: 0, Skipped: 0' in (base/'focused-tests.log').read_text()
assert '# pass 4' in (base/'node-helpers.log').read_text()
for name in ['boundaries','node-helpers','node-syntax','completion-node-syntax']:assert read(name+'-command.json')['exit_code']==0
artifacts=read('artifacts.json')
comparison=read('artifact-comparison.json')['java21']
assert not comparison['removed']
expected_added=sorted('dev/stargenesis/paper/ProtocolDeliveryTracker'+suffix+'.class' for suffix in ['', '$Batch', '$Completion', '$Expiry'])
assert comparison['added']==expected_added
names=['ProtocolNetworkService','ProtocolNetworkService$1','ProtocolNetworkService$MessageIdentity','ProtocolPlayerStore','ProtocolPlayerStore$Connection','ProtocolPlayerStore$ExpiredRelay','ProtocolPlayerStore$InboxRejectedException','ProtocolPlayerStore$ChipChange']
assert comparison['changed']==sorted('dev/stargenesis/paper/'+name+'.class' for name in names)
for name in [name for name in names if '$' in name]:
    assert (base/('baseline-'+name.replace('$','-')+'.log')).read_bytes()==(base/('java21-'+name.replace('$','-')+'.log')).read_bytes()
for label in ['baseline','java21','java25']:
    expected=read('baseline/identity.json' if label=='baseline' else label+'-build.json')['plugin_sha256']
    assert artifacts[label]['sha256']==expected
    for name in comparison['changed']+([] if label=='baseline' else comparison['added']):
        assert sha((base/'changed-classes'/label/name).read_bytes())==artifacts[label]['entries'][name]
sys.path.insert(0,str(base))
from protocol_review import checkpoint
runtime={};snapshots=0;records=0;semantic=[]
expected_failures=['before-admission_does_not_report_expired_while_storage_is_unresolved','expired_before_admission_never_enters_inbox',
    'before-admission_does_not_acknowledge_an_expired_queue_entry','after-admission_does_not_report_expired_while_storage_is_unresolved',
    'admitted_commit_has_one_success_and_no_expiry','after-admission_does_not_acknowledge_an_expired_queue_entry',
    'uncertain-commit_does_not_report_expired_while_storage_is_unresolved','uncertain_commit_reports_uncertainty_without_expiry']
for label in ['baseline','paper','folia','paper-completion','folia-completion']:
    result=read(label+'-runtime.json');directory=base/(label+'-runtime');completion=label.endswith('-completion')
    assert len(result['checks'])==(7 if completion else 21) and not result.get('error') and not result.get('cleanup_error')
    failures=[name for name,passed in result['checks'].items() if not passed]
    assert failures==(expected_failures if label=='baseline' else []) and result['passed']==(label!='baseline')
    script='protocol_local_completion_smoke.mjs' if completion else 'protocol_local_expiry_smoke.mjs'
    assert result['script_sha256']==sha((base/'runtime-scripts'/script).read_bytes())
    assert result['plugin_sha256']==artifacts['baseline' if label=='baseline' else 'java21']['sha256']
    fixture='protocol-local-completion' if completion else 'protocol-local-expiry'
    for name,digest in result['fixture']['sources'].items():assert digest==sha((base/'runtime-scripts/fixtures'/fixture/name).read_bytes())
    assert len(result['lifecycles'])==1 and result['lifecycles'][0]['exit_code']==0 and result['lifecycles'][0]['ready']
    assert (directory/'ops.json').read_text().strip()=='[]'
    assert 'allow-real-settlement: false' in (directory/'plugins/StarGenesis/config.yml').read_text()
    assert 'online-mode=false' in (directory/'server.properties').read_text()
    log=(directory/'server.log').read_text(); assert 'real-settlement=disabled' in log and 'StarGenesis ready' in log
    owner,peer=result['owners'];expected=({
        'initial_inbox':[1], 'committed_before_disconnect':[1,8], 'cleared_after_reconnect':[],
        'after_old_callback':[], 'new_delivery_after_reconnect':[9]} if completion else {
        'initial_inbox':[1], 'before-admission-before':[], 'before-admission-after':[8] if label=='baseline' else [],
        'after-admission-before':[], 'after-admission-after':[9], 'uncertain-commit-before':[], 'uncertain-commit-after':[10]})
    decoded={}
    for name,info in result['checkpoints'].items():
        path=directory/'checkpoints'/(name+'.state');raw=path.read_bytes();data=checkpoint(raw);snapshots+=1
        assert sha(raw)==info['sha256'] and data['owner']==info['owner']==owner and data['domain']==info['domain']
        decoded[name]=data
        if name in expected:
            assert not data['receipts']
            assert [e['payload'] for e in data['entries']]==['8:sequence='+str(len(str(n)))+':'+str(n) for n in expected[name]]
            assert all(e['sender']==peer and e['recipient']==owner and e['sender_name']==('SgLocalPeer' if completion else 'SgExpiryPeer')
                and e['expires_at']-e['sent_at']==1200 for e in data['entries'])
        else:assert name=='initial_chip' and data['equipped']=='genesis:protocol'
    assert len(decoded)==(6 if completion else 8)
    if completion:
        assert not result['fixture_held_player_completion']
        assert result['committed']==result['after-release']==result['final']==dict(pending=0,flushing=False)
        assert (directory/'checkpoints/cleared_after_reconnect.state').read_bytes()==(directory/'checkpoints/after_old_callback.state').read_bytes()
        final_name='new_delivery_after_reconnect'
    else:
        import re
        for stage in ['before-admission','after-admission','uncertain-commit']:
            assert result[stage+'-settled']==dict(pending=0,flushing=False)
            advance=re.search('SGEXPIRY ADVANCED '+stage+r' from=(\d+) to=(\d+)',log);assert advance
            start,end=map(int,advance.groups());assert 1<=end-start<=1200
            assert log.index('SGEXPIRY HELD '+stage)<advance.start()<log.index('SGEXPIRY RELEASED '+stage)
            for entry in decoded[stage+'-after']['entries']:assert entry['sent_at']<=start<end==entry['expires_at']
            sender=result[stage]['sender'];recipient=result[stage]['recipient']
            expired=sum('已过期' in line for line in sender);uncertain=sum('投递结果待确认' in line for line in sender)
            success=sum('收件箱新增' in line for line in recipient)
            assert expired==(1 if label=='baseline' or stage=='before-admission' else 0)
            assert uncertain==(1 if label!='baseline' and stage=='uncertain-commit' else 0)
            assert success==(1 if label!='baseline' and stage=='after-admission' else 0)
        if label!='baseline':
            assert (directory/'checkpoints/before-admission-before.state').read_bytes()==(directory/'checkpoints/before-admission-after.state').read_bytes()
            assert 'Could not acknowledge persisted protocol' not in log
        assert 'Injected uncertain inbox rename' not in log or 'Could not persist protocol inbox' in log
        final_name='uncertain-commit-after'
    final_files=list((directory/'plugins/StarGenesis/player-state').rglob('*.state'));assert len(final_files)==3
    for path in final_files:
        raw=path.read_bytes();data=checkpoint(raw);records+=1
        if data['domain']=='protocol-inbox':assert raw==(directory/'checkpoints'/(final_name+'.state')).read_bytes()
        else:assert data['equipped']=='genesis:protocol' and data['unlocked']==['genesis:protocol']
    runtime[label]=dict(passed=result['passed'],checks=len(result['checks']),failed=failures)
    if label!='baseline' and not completion:
        semantic.append({name:[{k:v for k,v in e.items() if k not in ['session_id','sent_at','expires_at']} for e in data['entries']]
            for name,data in decoded.items() if 'entries' in data})
assert semantic[0]==semantic[1]
first=read('first-runtime-fixture/baseline-runtime.json')
assert first['lifecycles'][0]['exit_code']==0 and 'Timeout' in first['error']
assert 'Unknown recipient' in (base/'first-runtime-fixture/baseline-runtime/server.log').read_text()
preparation_records=0
for path in (base/'first-runtime-fixture/baseline-runtime').rglob('*.state'):
    checkpoint(path.read_bytes());preparation_records+=1
processes=read('processes.json');assert all(p['exited'] and p['exit_code'] in [0,1] for p in processes)
print(json.dumps(dict(passed=True,manifest_payloads=len(manifest),source_files=404,tests=counts,runtime=runtime,
    final_records=records,snapshots=snapshots,preparation_records=preparation_records,new_expiry_runtime_semantics_equal=True,recorded_processes_exited=len(processes),
    limitations=['Controlled logical-clock advancement on shared-host real servers; not elapsed-lifetime or performance acceptance.',
    'Initial fixture queried a retired recipient as registered; failure and snapshots retained.',
    'No machine power loss, real players, organization signers or production settlement acceptance.']),indent=2))
