"""Review the committed bundle without Maven, servers, secrets or workspace absolute paths."""
from pathlib import Path
import hashlib, importlib.util, json, sys
sys.dont_write_bytecode = True
sha = lambda path: hashlib.sha256(Path(path).read_bytes()).hexdigest()

def without_hmac(value):
    if isinstance(value, dict):
        return {key:False if key in ['hmac_verified_locally','hmac_verified_against_temporary_local_test_key']
                else without_hmac(item) for key,item in value.items()}
    if isinstance(value, list): return [without_hmac(item) for item in value]
    return value

def review(path):
    path=Path(path);summary=json.loads(path.read_text());base=path.with_suffix('')
    assert json.loads((base/'manifest.json').read_text())==summary['files']
    for name,digest in summary['files'].items(): assert sha(base/name)==digest,name
    assert summary['implementation_commit']=='46e7569' and summary['fixture_commit']=='20db591'
    assert summary['new_tests']==45 and summary['targeted_tests']==101 and summary['node_reused_tests']==49
    for build in summary['builds'].values():
        assert build['counts']==dict(tests=699,errors=0,failures=0,skipped=0)
        assert build['signing_checks']==28 and build['signing_exit_code']==0
    before=(base/'probe/before-probe.log').read_text();after=(base/'probe/after-probe.log').read_text()
    assert before.count('FOLLOWED_LINK')==before.count('WROTE_TARGET')==before.count('DELETED_TARGET')==before.count('DELETED_LINK')==3
    assert after.count('REJECTED:IOException')==12
    assert before.endswith('fixtures_restored=true\n') and after.endswith('fixtures_restored=true\n')
    spec=importlib.util.spec_from_file_location('review',base/'binary-review.py')
    module=importlib.util.module_from_spec(spec);spec.loader.exec_module(module)
    output=[];checks=0;pids=[];snapshots=0;packets=0
    assert {(run['mode'],run['kind']) for run in summary['runtime']}=={
        (mode,kind) for mode in ['protocol','factory','arena'] for kind in ['paper','folia']}
    for run in summary['runtime']:
        directory=base/f"{run['mode']}-{run['kind']}";raw=json.loads((directory/'result.json').read_text())
        assert raw['passed'] and not raw.get('error') and len(raw['checks'])==run['checks'] and all(raw['checks'].values())
        assert raw['plugin_jar_sha256']==summary['plugin_sha256']
        assert raw['relay_path_scenario_sha256']==sha(base/'source/scripts/relay_outbox_path_scenario.mjs')
        assert raw['benchmark_script_sha256']==sha(base/'source/scripts/protocol_proxy_smoke.mjs')
        for name,digest in raw['admission_fixture']['sources'].items():
            source=base/'earlier-fixture'/name if run['mode']=='protocol' and run['kind']=='paper' and name=='ArenaInputFixture.java' else base/'source/scripts/fixtures/arena-input'/name
            assert sha(source)==digest
        assert len(raw['relay_outbox_paths']['faults'])==9
        assert len(raw['intentional_restarts'])=={'protocol':1,'factory':3,'arena':2}[run['mode']]
        assert raw['intentional_restarts'][0]['signal']=='SIGKILL'
        assert all(record['exit_code']==0 and record.get('signal') is None for record in raw['intentional_restarts'][1:])
        for record in raw['servers'].values(): assert record['exit_code']==0 and record.get('signal') is None
        for record in list(raw['servers'].values())+raw['intentional_restarts']:
            assert sha(directory/record['log_file'])==record['log_sha256']
            pids.append(record['pid'])
        report=module.review(directory,raw)
        local=json.loads((directory/'independent-review.json').read_text())
        assert local['hmac_verified_locally'] and report==without_hmac(local)
        output.append(report);checks+=len(raw['checks']);snapshots+=report['snapshot_count'];packets+=report['packets']
        if run['mode']=='protocol':
            snapshots+=len(report['existing_storage_regression']['snapshots'])
            packets+=len(report['existing_storage_regression']['packets'])
        if run['mode']=='factory':
            assert report['final']['sha256']==run['historical_final_sha256']
        if run['mode']=='arena':
            for name in ['offline_request_expires_without_late_execution','room_revision_and_partial_input_survive_crash',
                         'remote_turn_retry_advances_once','host_stop_removes_authoritative_room']:
                assert raw['checks'][name]
    factories=[r for r in output if r['domain']=='factory'];assert factories[0]['final']==factories[1]['final']
    return {'consistent':True,'manifest_files':len(summary['files']),'runtime_checks':checks,
            'path_faults':54,'decoded_snapshots':snapshots,'decoded_packets':packets,
            'factory_done_receipts':sum(r['final_receipts'] for r in factories),
            'recorded_server_lifecycles':len(pids),'distinct_server_pids':len(set(pids)),
            'scope':'Independent packet/checkpoint decoding, state hashes and conservation, exact retry/clear replay semantics and manifest/log verification. HMAC secrets remain local. Shared host, offline clients and owned-JVM crashes only; no isolated performance, physical power loss or human acceptance.'}

if __name__=='__main__': print(json.dumps(review(sys.argv[1]),indent=2))
