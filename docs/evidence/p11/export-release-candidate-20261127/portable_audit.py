"""Review release-candidate packaging evidence without binaries or private keys."""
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
    path = Path(path).resolve(); root = path.with_suffix('')
    summary = json.loads(path.read_text())
    assert summary['passed'] and summary['local_only'] and not summary['published_release']
    assert not summary['repository_tests_repeated'] and not summary['remote_workflow_executed']
    prefix = 'docs/evidence/p11/' + root.name + '/'
    names = set()
    for row in summary['files']:
        assert row['path'].startswith(prefix)
        name = row['path'][len(prefix):]; p = root / name
        assert p.resolve().is_relative_to(root) and not p.is_symlink() and name not in names
        names.add(name)
        assert sha(p) == row['sha256'] and p.stat().st_size == row['bytes'], name
    assert {str(p.relative_to(root)) for p in root.rglob('*') if p.is_file()} == names
    assert not list(root.rglob('.gitattributes'))
    plan = json.loads((root / 'plan.json').read_text())
    state = json.loads((root / 'state.json').read_text())
    dist = json.loads((root / 'distribution-review.json').read_text())
    reference = json.loads((root / 'source-verification-reference.json').read_text())
    assert reference == plan['source_verification'] == summary['source_verification']
    assert reference['production_commit'] == plan['production_commit'] == summary['production_commit'] == 'bd88108bec3bee2c599f4661e2313b0a7b0d6c06'
    assert plan['base_commit'] == state['base_commit'] == summary['base_commit']
    assert state['lifecycle'] == 'completed' and state['passed']
    assert dist['consistent'] and dist['version'] == plan['rehearsal_version'] == '4.0.0'
    assert len(plan['files']) == summary['source_files_verified'] == 484
    mutations = {row['path']: row for row in plan['mutations']}
    assert set(mutations) == {'pom.xml', *(f'stargenesis-{m}/pom.xml' for m in ['api', 'design', 'sim', 'integrations', 'paper'])}
    for row in plan['files']:
        name = 'recorded-gitattributes.txt' if row['path'] == '.gitattributes' else row['path']
        p = root / 'source' / name
        assert sha(p) == row['rehearsal_sha256']
        if row['path'] in mutations:
            before = root / 'original-source' / row['path']
            assert sha(before) == row['original_sha256'] == mutations[row['path']]['original_sha256']
            assert before.read_bytes().count(b'<version>4.0.0-SNAPSHOT</version>') == 1
            assert p.read_bytes() == before.read_bytes().replace(b'<version>4.0.0-SNAPSHOT</version>', b'<version>4.0.0</version>')
        else:
            assert row['original_sha256'] == row['rehearsal_sha256']
    expected = ['java21-resolve', 'java21-boundaries', 'java21-package', 'java21-sbom',
                'java21-assemble', 'java21-checksums', 'java21-asset-gate',
                'java25-resolve', 'java25-boundaries', 'java25-package']
    assert [c['name'] for c in state['checks']] == expected
    assert all(c['exit_code'] == 0 for c in state['checks'])
    frozen = json.loads((root / 'frozen-class-reference.json').read_text())
    for version in ['21', '25']:
        build = dist['jdk_builds'][version]
        assert build['production_classes'] == frozen[version] and len(frozen[version]) == 423
        assert build['classes_identical_to_matching_jdk_candidate'] == 423
        assert build['sdk_classes_identical_to_plugin'] == 29 and build['real_settlement_disabled']
        assert build['repository_tests_executed_in_packaging'] is False
        assert build['frozen_candidate_sha256'] == plan['frozen_candidates'][version] == reference['builds'][version]['plugin_sha256']
        assert build['plugin_sha256'] != build['frozen_candidate_sha256']
        assert summary['builds'][version] == {k: v for k, v in build.items() if k != 'production_classes'}
        command = next(c['command'] for c in state['checks'] if c['name'] == 'java' + version + '-package')
        assert command == ['sh', 'mvnw', '-B', '-ntp', '-DskipTests', 'clean', 'package']
        log = (root / 'checks' / ('java' + version + '-package.log')).read_text()
        assert 'BUILD SUCCESS' in log and 'Tests are skipped.' in log
        assert 'Tests run:' not in log
        values = json.loads((root / 'checks' / ('java' + version + '-resolve.log')).read_text())
        assert values['PROJECT_VERSION'] == '4.0.0'
    sums = dict(line.split('  ', 1)[::-1] for line in (root / 'dist/SHA256SUMS.txt').read_text().splitlines())
    assert sums == dist['distribution_assets'] and len(sums) == 13
    assert sums['StarGenesis.jar'] == dist['jdk_builds']['21']['plugin_sha256']
    assert sums['StarGenesis-Integrations-SDK.jar'] == dist['jdk_builds']['21']['sdk_sha256']
    for name, digest in sums.items():
        if name.endswith('.jar'): continue
        assert sha(root / 'dist' / name) == digest
        if name.endswith('.mjs') or name == 'organization_signer.example.json':
            assert sha(root / 'source/scripts' / name) == digest
        elif name.endswith('.md'):
            assert sha(root / 'source/docs' / name) == digest
    sys.path.insert(0, str(root / 'source/scripts'))
    spec = importlib.util.spec_from_file_location('assets', root / 'source/scripts/verify_release_assets.py')
    assets = importlib.util.module_from_spec(spec); spec.loader.exec_module(assets)
    assert set(sums) == assets.ASSETS
    assert assets.verify_sboms(root / 'dist', '4.0.0') == dist['sbom_components'] == summary['sbom_components'] == 61
    gate = json.loads((root / 'checks/java21-asset-gate.log').read_text())
    assert gate == dict(verified=True, version='4.0.0', assets=14, sdk_classes=29, sbom_components=61)
    assert (root / 'checks/java21-checksums.log').read_text().splitlines() == [n + ': OK' for n in sums]
    checked_signatures = signatures(root)
    exercise = json.loads((root / 'distribution-exercise.json').read_text())
    assert exercise['passed'] and len(exercise['commands']) == 18
    assert [c['exit_code'] for c in exercise['commands']] == [0] * 15 + [1, 0, 0]
    assert exercise['review_signature_verified'] and exercise['altered_review_rejected'] and exercise['organization_signer_import_and_help']
    pids = {state['coordinator_pid'], *(c['pid'] for c in state['checks']), *(c['pid'] for c in exercise['commands'])}
    assert summary['cleanup']['all_recorded_processes_exited'] and summary['cleanup']['pids'] == sorted(pids)
    return dict(passed=True, files=len(names), source_files=484, version_changes=6,
                production_classes_each=423, sdk_classes_each=29, assets=14, sbom_components=61,
                bundled_cli_commands=18, signatures=checked_signatures, recorded_exited_pids=len(pids),
                repository_tests_repeated=False,
                scope='Packaging, source, SBOM, checksum and signature review. JAR inventories and exits are recorded local observations; snapshot tests remain separately referenced. No release or performance transfer.')


if __name__ == '__main__':
    print(json.dumps(audit(sys.argv[1]), indent=2))
