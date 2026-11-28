"""Portable, independent review of laboratory background storage and debugger runtime evidence."""
import hashlib,io,json,sys,tarfile,xml.etree.ElementTree as ET
from pathlib import Path
sys.dont_write_bytecode=True
base=Path(sys.argv[1]).resolve();sys.path.insert(0,str(base))
import review_replays as replay
import review_programs as programs
import protocol_review as protocol
sha=lambda raw:hashlib.sha256(raw).hexdigest()
inventory=json.loads((base/'inventory.json').read_text())
for name,expected in inventory['files'].items():
    path=base/name;assert path.resolve().is_relative_to(base) and not path.is_symlink()
    raw=path.read_bytes();assert expected=={'bytes':len(raw),'sha256':sha(raw)},name
with tarfile.open(base/'payload.tar.gz') as archive:
    members=archive.getmembers()
    assert all(m.isfile() and not Path(m.name).is_absolute() and '..' not in Path(m.name).parts for m in members)
    assert len({m.name for m in members})==len(members)
    payload={m.name:archive.extractfile(m).read() for m in members}
assert set(payload)==set(inventory['payload'])
for name,raw in payload.items():assert inventory['payload'][name]=={'bytes':len(raw),'sha256':sha(raw)},name
obj=lambda name:json.loads(payload[name]);text=lambda name:payload[name].decode()
for jdk in ['java21','java25']:
    with tarfile.open(fileobj=io.BytesIO(payload[jdk+'/reports.tar.gz'])) as archive:
        suites=[ET.fromstring(archive.extractfile(m).read()) for m in archive.getmembers()
                if m.isfile() and Path(m.name).name.startswith('TEST-') and m.name.endswith('.xml')]
    totals={key:sum(int(s.get(key,0)) for s in suites) for key in ['tests','failures','errors','skipped']}
    assert totals==dict(tests=1398,failures=0,errors=0,skipped=0) and len(suites)==137
    assert obj(jdk+'/build.json')=={'junit':dict(totals,suites=137),'plugin_sha256':inventory['artifacts'][jdk]}
    diff=obj('jar-diff.json')[jdk]
    assert not diff['removed']
    assert len(diff['added'])==8 and all(name.startswith(('dev/stargenesis/paper/LaboratoryPlayerStore','dev/stargenesis/paper/ProgramDebugSession$Application.')) for name in diff['added'])
    allowed=tuple('dev/stargenesis/paper/'+name for name in ['LaboratoryMenu','LaboratorySession','ProgramDebugMenu','ProgramDebugSession','PlayerStorageWorker','StarGenesisPlugin'])
    assert len(diff['changed'])==10 and all(name.startswith(allowed) for name in diff['changed'])
assert all(row['exit_code']==0 for row in obj('build-commands.json'))
assert 'Tests run: 67, Failures: 0, Errors: 1, Skipped: 0' in text('focused.log')
assert 'Tests run: 67, Failures: 0, Errors: 0, Skipped: 0' in text('focused-fixed.log')
with tarfile.open(fileobj=io.BytesIO(payload['first-focused-reports.tar.gz'])) as archive:
    xml=ET.fromstring(archive.extractfile('TEST-dev.stargenesis.paper.LaboratoryPlayerStoreTest.xml').read())
    assert xml.get('tests')=='9' and xml.get('errors')=='1' and xml.get('failures')=='0'
    assert 'CommitUncertainException' in next(xml.iter('error')).get('type')
assert obj('focused-command.json')['exit_code']==1 and obj('focused-fixed-command.json')['exit_code']==0
assert 'Ran 32 tests' in text('support.log') and '# tests 4\n' in text('support.log') and '# fail 0\n' in text('support.log')
assert obj('support-command.json')['exit_code']==0
results={};raw_records={};decoded={};final_records={};program_records=program_hashes=protocol_records=0
stages=['open-read','action-write','run-read','run-write','debug-read','debug-write','reset-write']
worker_ticks={'initial':0,'peer_initial':0,'after_read':0,'after_action':1,'after_run_read':2,'after_run_write':3,'after_debug_read':3,'after_debug_write':4,'after_reset':0,'closed_action':1,'closed_debug':2,'stale_debug':3,'before_expiry':3,'after_expiry':4,'after_disconnect':5,'after_shutdown':6,'recovered':6,'after_restart_action':7,'peer_final':0}
menu_ticks={'before':0,'applied':1,'advanced':2,'before-crash':2,'recovered-applied':3}
for name in sorted(payload):
    if '/' in name or not name.endswith('-result.json'):continue
    label=name.removesuffix('-result.json');result=obj(name);results[label]=result
    baseline=label=='baseline-paper';menus=label.startswith('menus-');prefix='runtime-'+label+'/'
    assert result['plugin_sha256']==inventory['baseline' if baseline else 'artifacts']['java21']
    script='source/scripts/'+('program_debug_smoke.mjs' if menus else 'laboratory_player_worker_smoke.mjs')
    assert result['script_sha256']==sha(payload[script])
    for file,key in [('server.log','server_log_sha256'),('commands.log','command_log_sha256')]:assert sha(payload[prefix+file])==result[key]
    assert obj(prefix+'ops.json')==[] and 'allow-real-settlement: false' in text(prefix+'plugins/StarGenesis/config.yml')
    assert result['lifecycle']=='completed' and not result.get('error') and not result.get('cleanup_error')
    failures=[key for key,value in result['checks'].items() if not value]
    if baseline:
        assert not result['passed'] and len(result['checks'])==35
        assert set(failures)=={stage+'_'+check for stage in stages for check in ['storage_on_worker','global_heartbeat_before_release','player_heartbeat_before_release']}
    else:assert result['passed'] and not failures and len(result['checks'])==(18 if menus else 65)
    lifecycles=result['lifecycles'];assert all(row['ready'] for row in lifecycles)
    if menus:assert len(lifecycles)==2 and lifecycles[0]['signal']=='SIGKILL' and lifecycles[1]['exit_code']==0
    else:
        assert len(lifecycles)==(1 if baseline else 3) and all(row['exit_code']==0 and row['signal'] is None for row in lifecycles)
        fixture=result['fixture'];assert fixture['compile_exit']==fixture['archive_exit']==0
        for file,digest in fixture['sources'].items():assert sha(payload['source/scripts/fixtures/laboratory-player-worker/'+file])==digest
    raw_records[label]={};decoded[label]={}
    for key,row in result['checkpoints'].items():
        raw=payload[prefix+'checkpoints/'+key+'.state'];assert sha(raw)==(row if menus else row['sha256'])
        owner,domain,fields=protocol.record(raw)
        if not menus:assert owner==row['owner'] and domain==row['domain']
        else:assert owner==result['owners'][0] and domain=='laboratory'
        raw_records[label][key]=raw
        if domain=='laboratory':decoded[label][key]=replay.replay(raw,owner,(menu_ticks if menus else worker_ticks)[key])
        else:
            assert domain=='program';value=programs.read_record(raw,owner)
            program_records+=1;program_hashes+=value['hashes_verified'];decoded[label][key]=value
    raw=raw_records[label];states=decoded[label]
    if menus:
        assert raw['advanced']==raw['before-crash']
        for key,status in [('ready','已执行 0/2'),('breakpoint','断点 harvest'),('complete','拟执行动作 1'),('page-two-breakpoint','已执行 45/47'),('arithmetic-error','执行失败 ARITHMETIC_ERROR'),('restarted','快照 tick 2')]:
            assert len(result['views'][key])==54 and status in result['views'][key][51]
        assert '拟执行动作 0' in result['views']['arithmetic-error'][51]
        for file in ['long-program.json','error-program.json']:
            programs.program(payload[prefix+file],result['owners'][0]);program_hashes+=1
    else:
        log=text(prefix+'server.log')
        for stage in stages:
            release=log.index('SGLABWORKER RELEASED '+stage);assert log.index('SGLABWORKER HELD '+stage)<release
            for kind in ['HEARTBEAT','ENTITY']:assert (log.index('SGLABWORKER '+kind+' '+stage)<release)==(not baseline)
            if not baseline:assert 'SGLABWORKER HELD '+stage+' global=false thread=StarGenesis-laboratory-player-storage' in log
        assert raw['initial']==raw['after_read']==raw['after_reset']
        assert raw['after_run_write']==raw['after_debug_read']
        assert raw['peer_initial']==raw['peer_final'] and raw['initial_program']==raw['final_program']
        if not baseline:
            assert raw['stale_debug']==raw['before_expiry'] and raw['after_shutdown']==raw['recovered']
            assert 'delay_ms=31500' in log and '超过 30 秒' in text(prefix+'commands.log')
            assert log.index('SGLABWORKER RELEASED shutdown')<log.index('StarGenesis stopped cleanly',log.index('SGLABWORKER HELD shutdown'))
    final_records[label]={}
    for file,raw in payload.items():
        if not file.startswith(prefix+'plugins/StarGenesis/player-state/') or not file.endswith('.state'):continue
        owner,domain,fields=protocol.record(raw)
        assert file==prefix+'plugins/StarGenesis/player-state/'+owner+'/'+domain+'.state'
        key=(owner,domain);assert key not in final_records[label];final_records[label][key]=raw
        if domain=='laboratory':
            expected=(0 if owner==result['owners'][1] or baseline else 3 if menus else 7)
            replay.replay(raw,owner,expected)
        elif domain=='program':
            value=programs.read_record(raw,owner);program_records+=1;program_hashes+=value['hashes_verified']
        else:
            assert domain=='protocol-chips';value=protocol.checkpoint(raw);protocol_records+=1
            assert not value['unlocked'] and not value['equipped']
        snapshots=[name for name,value in raw_records[label].items() if protocol.record(value)[:2]==key]
        if snapshots:assert raw==raw_records[label][snapshots[-1]],(label,key,snapshots[-1])
    assert len(final_records[label])==5,(label,len(final_records[label]))
assert set(results)=={'baseline-paper','fixed-paper','fixed-folia','menus-paper','menus-folia'}
assert raw_records['menus-paper']==raw_records['menus-folia']
assert raw_records['fixed-paper']==raw_records['fixed-folia']
for key,raw in raw_records['baseline-paper'].items():assert raw_records['fixed-paper'][key]==raw
assert final_records['fixed-paper']==final_records['fixed-folia'] and final_records['menus-paper']==final_records['menus-folia']
processes=obj('processes.json');assert processes['all_exited'] and not processes['live_recorded_pids']
assert not obj('secret-scan.json')['private_key_files']
assert obj('target-artifact.json')['sha256']==inventory['artifacts']['java21']
print(json.dumps(dict(passed=True,base_commit=inventory['base_commit'],payload_files=len(payload),full_junit_tests_per_jdk=1398,junit_suites=137,new_java_tests=13,focused_tests_before_last_two_additions=67,python_tests=32,node_helper_tests=4,runtime_checks=166,worker_checks_per_server=65,debugger_checks_per_server=18,baseline_checks=35,baseline_failed_checks=21,first_focused_errors=1,decoded_laboratory_records=replay.records,recomputed_grid_hashes=replay.grid_hashes,independently_replayed_frames=replay.frames_verified,decoded_program_records=program_records,recomputed_program_hashes=program_hashes,decoded_protocol_records=protocol_records,final_player_files=sum(len(value) for value in final_records.values()),recorded_pids_exited=len(processes['pids']),artifacts=inventory['artifacts'],goal_complete=False),ensure_ascii=False,indent=2))
