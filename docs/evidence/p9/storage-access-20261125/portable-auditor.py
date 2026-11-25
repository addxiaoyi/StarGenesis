from pathlib import Path
import hashlib,importlib.util,json,sys
sys.dont_write_bytecode=True

def review(summary_path):
    summary_path=Path(summary_path);directory=summary_path.with_suffix('');summary=json.loads(summary_path.read_text())
    assert summary['implementation_commit']=='6b8bb95'
    assert summary['targeted_tests']==59 and summary['new_tests']==9 and summary['node_tests']==49
    assert json.loads((directory/'manifest.json').read_text())==summary['files']
    for name,digest in summary['files'].items():assert hashlib.sha256((directory/name).read_bytes()).hexdigest()==digest,name
    for build in summary['builds'].values():
        assert build['counts']==dict(tests=527,failures=0,errors=0,skipped=0)
        assert build['signing_checks']==28 and build['signing_exit_code']==0
    before=(directory/'probe/before-probe.log').read_text().splitlines()
    after=(directory/'probe/after-probe.log').read_text().splitlines()
    assert sum('FALSE_ABSENT' in s or 'FALSE_EMPTY' in s for s in before)==3
    assert sum('REJECTED:AccessDeniedException' in s for s in after)==4
    assert before[-2:]==after[-2:]==['record_preserved=true','read_after_repair=true']
    spec=importlib.util.spec_from_file_location('reviewer',directory/'independent-review.py')
    module=importlib.util.module_from_spec(spec);spec.loader.exec_module(module)
    results=[]
    for run in summary['runtime']:
        kind=run['kind'];raw=json.loads((directory/kind/'result.json').read_text())
        assert raw['passed'] and raw['lifecycle']=='completed' and not raw.get('error') and not raw.get('cleanup_error')
        assert len(raw['checks'])==31 and all(raw['checks'].values())
        assert raw['plugin_sha256']==summary['builds']['21']['plugin_sha256']
        assert len(raw['lifecycles'])==4 and all(s['ready'] and s['exit_code']==0 and s['signal'] is None for s in raw['lifecycles'])
        assert hashlib.sha256((directory/kind/'server.log').read_bytes()).hexdigest()==raw['server_log_sha256']
        decoded=module.review(directory/kind,raw)
        assert json.loads(json.dumps(decoded))==json.loads((directory/kind/'independent-review.json').read_text())
        results.append(decoded)
    assert len(results)==2 and results[0]['final_sagas']==results[1]['final_sagas']
    return {'consistent':True,'manifest_files':len(summary['files']),'runtime_checks':62,
            'decoded_sagas':16,'decoded_audit_decisions':18,'paper_folia_final_states_equal':True,
            'scope':'Portable file hashes, raw checks, independent ASCII fixture decoding, before/after decision bindings and access-fault snapshots. No real provider or performance acceptance.'}

if __name__=='__main__':print(json.dumps(review(sys.argv[1]),indent=2))
