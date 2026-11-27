"""Read-only guards for the frozen export candidate; never starts a server."""
from pathlib import Path
import hashlib
import json


def verify():
    work = Path(__file__).resolve().parent
    repo = work.parents[1]
    inputs = json.loads((work / 'frozen-inputs.json').read_text())
    sha = lambda p: hashlib.sha256(p.read_bytes()).hexdigest()
    assert sha(work / 'java21.jar') == inputs['plugin_sha256']
    for name, digest in inputs['tools'].items():
        assert sha(work / 'tools' / name) == digest
    for name, digest in json.loads((work / 'analysis-inputs.json').read_text())['files'].items():
        assert sha(work / name) == digest
    path = repo / inputs['required_storage_evidence']
    assert sha(path) == inputs['evidence_sha256']
    evidence = json.loads(path.read_text())
    assert evidence['passed'] and evidence['production_commit'] == inputs['source_commit']
    assert evidence['builds']['21']['plugin_sha256'] == inputs['plugin_sha256']
    assert evidence['builds']['21']['maven'] == dict(tests=1171, failures=0, errors=0, skipped=0)
    assert evidence['native_cases_each'] == 14 and evidence['runtime_checks'] == 100
    for row in evidence['files']:
        assert sha(repo / row['path']) == row['sha256']
        assert (repo / row['path']).stat().st_size == row['bytes']
    audit_path = path.with_name(path.stem + '-audit.json')
    assert sha(audit_path) == inputs['evidence_audit_sha256']
    audit = json.loads(audit_path.read_text())
    assert audit['passed'] and audit['manifest_sha256'] == sha(path)
    assert audit['portable_audit']['runtime_checks'] == 100
    assert audit['portable_audit']['native_cases'] == 28
    assert all(case['rejected'] for case in audit['negative_cases'])
    checkout_path = path.with_name(path.stem + '-checkout-audit.json')
    assert sha(checkout_path) == inputs['evidence_checkout_audit_sha256']
    checkout = json.loads(checkout_path.read_text())
    assert checkout['passed'] and checkout['manifest_sha256'] == sha(path)
    assert [case['core_autocrlf'] for case in checkout['checks']] == ['false', 'true']
    assert all(case['byte_exact'] and case['audit_exit_code'] == 0 for case in checkout['checks'])
    assert evidence['cleanup']['all_observed_processes_exited']
    return {'passed': True, 'plugin_sha256': inputs['plugin_sha256'],
            'source_commit': inputs['source_commit'], 'storage_evidence_sha256': sha(path),
            'scope': 'Frozen artifact, scripts and completed export verification only; no performance result.'}


if __name__ == '__main__':
    print(json.dumps(verify(), indent=2))
