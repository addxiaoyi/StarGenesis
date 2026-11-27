"""Recompute current release rehearsal evidence without Java, private keys or running services."""
from pathlib import Path
import base64
import hashlib
import importlib.util
import json
import re
import sys
import xml.etree.ElementTree as ET

sys.dont_write_bytecode = True
sha = lambda path: hashlib.sha256(path.read_bytes()).hexdigest()


def signatures(root):
    sys.path.insert(0, str(root))
    from review_clones import package
    from cryptography.exceptions import InvalidSignature
    from cryptography.hazmat.primitives.serialization import load_der_public_key
    folder = root / 'distribution-fixtures'
    public = json.loads((folder / 'publisher.json').read_text())
    key_bytes = base64.b64decode(public['publicKeyBase64'], validate=True)
    assert hashlib.sha256(key_bytes).hexdigest() == public['keyFingerprint']
    exercise = json.loads((root / 'distribution-exercise.json').read_text())
    examples = ['blueprint', 'program', 'protocol', 'contract', 'arena_ruleset', 'arena_ruleset-v2']
    assert [r['example'] for r in exercise['design_examples']] == examples
    for row in exercise['design_examples']:
        path = folder / (row['example'] + '.sgdesign')
        assert sha(path) == row['artifact_sha256']
        decoded = package(path.read_bytes(), public)
        source = json.loads((root / 'source/stargenesis-design/src/main/resources/examples' / (row['example'] + '.json')).read_text())
        assert decoded == source
    signed = json.loads((folder / 'review-signature.json').read_text())
    assert signed['publicKeyBase64'] == public['publicKeyBase64'] and signed['keyFingerprint'] == public['keyFingerprint']
    assert signed['reviewer'] == public['author'] and signed['decision'] == 'approve'
    signature = base64.b64decode(signed['signatureBase64'], validate=True)
    statement = ('StarGenesis/ArenaReviewDecision/1\n' + 'a' * 64 + '\n' + public['author'] + '\nAPPROVE\n').encode()
    key = load_der_public_key(key_bytes)
    key.verify(signature, statement)
    try:
        key.verify(signature, statement.replace(b'a' * 64, b'b' * 64))
    except InvalidSignature:
        pass
    else:
        raise AssertionError('Altered reviewer statement was accepted')
    return {'design_signatures': 6, 'review_signatures': 1, 'altered_review_rejected': True}


def audit(path):
    assert __debug__
    path = Path(path).resolve()
    root = path.with_suffix('')
    summary = json.loads(path.read_text())
    assert summary['passed'] is True and summary['local_only'] is True
    assert summary['published_release'] is False and summary['remote_workflow_executed'] is False
    prefix = 'docs/evidence/p11/' + root.name + '/'
    names = set()
    for row in summary['files']:
        assert row['path'].startswith(prefix)
        name = row['path'][len(prefix):]
        file = root / name
        assert file.resolve().is_relative_to(root) and not file.is_symlink() and name not in names
        names.add(name)
        assert sha(file) == row['sha256'] and file.stat().st_size == row['bytes'], name
    assert {str(p.relative_to(root)) for p in root.rglob('*') if p.is_file()} == names
    plan = json.loads((root / 'plan.json').read_text())
    state = json.loads((root / 'state.json').read_text())
    dist = json.loads((root / 'distribution-review.json').read_text())
    frozen = json.loads((root / 'frozen-class-reference.json').read_text())
    assert plan['base_commit'] == state['base_commit'] == summary['base_commit']
    assert plan['production_commit'] == summary['production_commit'] == '41534b0d0efafbd9b994ff98abff5dce703f00a4'
    assert state['lifecycle'] == 'completed' and state['passed']
    assert plan['rehearsal_version'] == state['rehearsal_version'] == summary['rehearsal_version'] == '4.0.0'
    assert summary['frozen_candidates'] == plan['frozen_candidates']
    assert len(plan['mutations']) == summary['changed_poms_in_temporary_copies'] == 6
    assert len(plan['files']) == summary['source_files_verified'] == 479
    assert summary['source_path_overrides'] == {'.gitattributes': 'source/recorded-gitattributes.txt'}
    for row in plan['files']:
        name = 'recorded-gitattributes.txt' if row['path'] == '.gitattributes' else row['path']
        assert sha(root / 'source' / name) == row['rehearsal_sha256']
    assert not any(root.rglob('.gitattributes')), 'Archived source attributes must remain inert'
    for row in plan['mutations']:
        before = (root / 'original-source' / row['path']).read_bytes()
        after = (root / 'rehearsal-source' / row['path']).read_bytes()
        assert hashlib.sha256(before).hexdigest() == row['before_sha256']
        assert hashlib.sha256(after).hexdigest() == row['after_sha256']
        assert before.replace(b'<version>4.0.0-SNAPSHOT</version>', b'<version>4.0.0</version>') == after
        assert after == (root / 'source' / row['path']).read_bytes()
    common = ['resolve', 'python', 'boundaries', 'verify', 'node', 'etcd-store', 'etcd-read']
    expected = ['java21-' + n for n in common + ['sbom', 'assemble', 'checksums', 'asset-gate']]
    expected += ['java25-' + n for n in common]
    assert [r['name'] for r in state['checks']] == expected
    assert all(r['exit_code'] == 0 and r['finished_at'] for r in state['checks'])
    asset_gate = json.loads((root / 'checks/java21-asset-gate.log').read_text())
    assert asset_gate == {'verified': True, 'version': '4.0.0', 'assets': 14, 'sdk_classes': 29, 'sbom_components': 61}
    for version in ['21', '25']:
        tests = dict(tests=0, failures=0, errors=0, skipped=0)
        cases = 0
        for file in (root / ('java' + version) / 'reports').glob('TEST-*.xml'):
            suite = ET.parse(file).getroot()
            for key in tests:
                tests[key] += int(suite.attrib[key])
            cases += len(suite.findall('testcase'))
            assert not suite.findall('.//failure') and not suite.findall('.//error') and not suite.findall('.//skipped')
        assert tests == dist['jdk_builds'][version]['maven'] == dict(tests=1153, failures=0, errors=0, skipped=0)
        assert cases == 1153
        node = (root / 'checks' / ('java' + version + '-node.log')).read_text()
        for field, value in [('tests', 135), ('pass', 135), ('fail', 0), ('cancelled', 0), ('skipped', 0)]:
            assert re.findall(r'^# ' + field + r' (\d+)$', node, re.M) == [str(value)]
        assert re.search(r'Ran 32 tests in [\d.]+s\s+OK\s*$', (root / 'checks' / ('java' + version + '-python.log')).read_text())
        assert '[INFO] BUILD SUCCESS' in (root / 'checks' / ('java' + version + '-verify.log')).read_text()
        assert summary['builds'][version] == {k: v for k, v in dist['jdk_builds'][version].items() if k != 'production_classes'}
        build = dist['jdk_builds'][version]
        assert build['production_classes'] == frozen[version] and len(frozen[version]) == 421
        assert build['classes_identical_to_matching_jdk_candidate'] == plan['production_class_count'][version] == 421
        assert build['frozen_candidate_sha256'] == plan['frozen_candidates'][version]
    sums = dict(line.split('  ', 1)[::-1] for line in (root / 'dist/SHA256SUMS.txt').read_text().splitlines())
    assert sums == dist['distribution_assets'] and len(sums) == 13
    for name, digest in sums.items():
        if not name.endswith('.jar'):
            assert sha(root / 'dist' / name) == digest
        if name.endswith('.mjs') or name == 'organization_signer.example.json':
            assert sha(root / 'source/scripts' / name) == digest
        elif name.endswith('.md'):
            assert sha(root / 'source/docs' / name) == digest
    assert sums['StarGenesis.jar'] == summary['builds']['21']['plugin_sha256']
    assert sums['StarGenesis-Integrations-SDK.jar'] == summary['builds']['21']['sdk_sha256']
    sys.path.insert(0, str(root / 'source/scripts'))
    spec = importlib.util.spec_from_file_location('assets', root / 'source/scripts/verify_release_assets.py')
    assets = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(assets)
    assert assets.verify_sboms(root / 'dist', '4.0.0') == summary['sbom_components'] == 61
    sys.path.insert(0, str(root))
    from review_etcd import review_store, review_read
    expected_etcd = json.loads((root / 'independent-etcd-review.json').read_text())
    for version in ['21', '25']:
        for case, reviewer, name in [('store', review_store, 'arena-cluster-store'), ('read', review_read, 'arena-cluster-read-fence')]:
            folder = root / ('java' + version) / name
            raw = json.loads((folder / 'result.json').read_text())
            assert raw['plugin_sha256'] == summary['builds'][version]['plugin_sha256']
            assert reviewer(folder) == expected_etcd['java' + version + '-' + case]
    assert expected_etcd['java21-store']['normalized_snapshots'] == expected_etcd['java25-store']['normalized_snapshots']
    exercise = json.loads((root / 'distribution-exercise.json').read_text())
    assert exercise['passed'] and exercise['altered_review_rejected'] and exercise['review_signature_verified']
    assert len(exercise['commands']) == 18
    assert [r['exit_code'] for r in exercise['commands']] == [0] * 15 + [1, 0, 0]
    signed = signatures(root)
    assert summary['recorded_processes_confirmed_exited'] and summary['no_live_process_with_working_directory_under_rehearsal']
    return {'passed': True, 'files': len(names), 'source_files': 479, 'java_tests_each': 1153,
            'node_tests_each': 135, 'python_tests_each': 32, 'etcd_checks_each': 23,
            'production_classes_each': 421, 'distribution_assets': 14, 'sbom_components': 61,
            'independent_signatures': signed, 'observed_exited_pids': len(summary['recorded_processes_confirmed_exited']),
            'scope': 'Portable source, XML, transcript, checksum, signature and etcd snapshot review. JAR class inventories and process exits are recorded local observations; binaries are retained in the local candidate directory. No publication or performance transfer.'}


if __name__ == '__main__':
    print(json.dumps(audit(sys.argv[1]), indent=2))
