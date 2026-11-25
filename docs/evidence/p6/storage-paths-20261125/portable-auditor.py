"""Offline hash, binary-state, receipt and complete runtime review for the path fix."""
from pathlib import Path
import hashlib, importlib.util, json, sys
sys.dont_write_bytecode=True
sha=lambda path:hashlib.sha256(Path(path).read_bytes()).hexdigest()

def review(path):
    path=Path(path); summary=json.loads(path.read_text()); base=path.with_suffix('')
    assert json.loads((base/'manifest.json').read_text())==summary['files']
    for name,digest in summary['files'].items(): assert sha(base/name)==digest,name
    assert summary['implementation_commit']=='bd403ae' and summary['new_tests']==17 and summary['targeted_tests']==63
    for build in summary['builds'].values():
        assert build['counts']==dict(tests=654,failures=0,errors=0,skipped=0)
        assert build['signing_checks']==28 and build['signing_exit_code']==0
    assert summary['node_reused_tests']==49
    before=(base/'probe/before-probe.log').read_text(); after=(base/'probe/after-probe.log').read_text()
    assert before.count('REPLACED_LINK')==3 and 'relay_directory_load=FOLLOWED_LINK' in before
    assert 'relay_directory_prepare=CREATED_IN_LINK_TARGET' in before
    assert after.count('REJECTED:IOException')==5 and before.endswith('fixture_restored=true\n') and after.endswith('fixture_restored=true\n')
    spec=importlib.util.spec_from_file_location('path_review',base/'binary-review.py')
    module=importlib.util.module_from_spec(spec); spec.loader.exec_module(module)
    reports=[]
    for run in summary['runtime']:
        directory=base/run['kind']; raw=json.loads((directory/'result.json').read_text())
        assert raw['passed'] and not raw.get('error') and len(raw['checks'])==50 and all(raw['checks'].values())
        assert raw['plugin_jar_sha256']==summary['plugin_sha256']
        assert len(raw['intentional_restarts'])==3 and raw['intentional_restarts'][0]['signal']=='SIGKILL'
        assert all(record['exit_code']==0 for record in raw['servers'].values())
        for record in list(raw['servers'].values())+raw['intentional_restarts']:
            assert sha(directory/record['log_file'])==record['log_sha256']
        for record in raw['intentional_restarts'][1:]:
            assert record['exit_code']==0 and record['signal'] is None
            log=(directory/record['log_file']).read_text()
            assert 'Cannot load virtual factory or relay checkpoints' in log and 'StarGenesis ready' not in log
        independent=module.review(directory,raw)
        local=json.loads((directory/'independent-review.json').read_text())
        assert local['hmac_verified_locally'] and not independent['hmac_verified_locally']
        local['hmac_verified_locally']=False; assert local==independent
        assert independent['snapshot_files']==14 and independent['final_receipts']==12
        replay=json.loads((directory/'exact-replay.json').read_text())
        assert replay['exact_replay_equal'] and replay['commands']==7 and replay['tick']==5 and replay['member_components']==28
        assert replay['checkpoint_sha256']==independent['final']['sha256']==run['historical_final_sha256']
        reports.append(independent)
    assert len(reports)==2 and reports[0]['final']==reports[1]['final']
    return {'consistent':True,'manifest_files':len(summary['files']),'runtime_checks':100,'snapshot_files':28,
            'final_receipts':24,'independently_recomputed_factory_hashes':12,'final_states_identical':True,
            'scope':'Independent standard-library binary decoding, state-hash and conservation review, plus exact replay report and historical byte equality. HMAC secrets are excluded; their verification was local. Shared-host, offline-client and owned-process crash validation only.'}

if __name__=='__main__': print(json.dumps(review(sys.argv[1]),indent=2))
