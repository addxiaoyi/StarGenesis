"""Recheck archived build, assembly and etcd evidence without Java or private keys."""
from pathlib import Path
import hashlib
import json
import sys
import xml.etree.ElementTree as ET
sys.dont_write_bytecode = True


def review_archive(path):
    assert __debug__, 'Run without Python optimization'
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
        assert file.resolve().is_relative_to(root) and name not in names
        names.add(name)
        raw = file.read_bytes()
        assert hashlib.sha256(raw).hexdigest() == row['sha256'] and len(raw) == row['bytes'], name
    assert {str(p.relative_to(root)) for p in root.rglob('*') if p.is_file()} == names
    plan = json.loads((root / 'plan.json').read_text())
    state = json.loads((root / 'state.json').read_text())
    dist = json.loads((root / 'distribution-review.json').read_text())
    assert state['lifecycle'] == 'completed' and state['passed']
    assert len(plan['mutations']) == 6
    for row in plan['mutations']:
        before = (root / 'original-source' / row['path']).read_bytes()
        after = (root / 'rehearsal-source' / row['path']).read_bytes()
        assert hashlib.sha256(before).hexdigest() == row['before_sha256']
        assert hashlib.sha256(after).hexdigest() == row['after_sha256']
        assert before.replace(b'<version>4.0.0-SNAPSHOT</version>', b'<version>4.0.0</version>') == after
    assert all(record['exit_code'] == 0 for record in state['checks'])
    for version in ['21', '25']:
        tests = dict(tests=0, failures=0, errors=0, skipped=0)
        for file in (root / ('java' + version) / 'reports').glob('TEST-*.xml'):
            suite = ET.parse(file).getroot()
            for key in tests:
                tests[key] += int(suite.attrib[key])
        assert tests == dist['jdk_builds'][version]['maven'] == dict(tests=870, failures=0, errors=0, skipped=0)
        assert '# pass 135\n' in (root / 'checks' / ('java' + version + '-node.log')).read_text()
        assert '# fail 0\n' in (root / 'checks' / ('java' + version + '-node.log')).read_text()
        assert 'Ran 24 tests' in (root / 'checks' / ('java' + version + '-python.log')).read_text()
        assert summary['builds'][version] == {k: v for k, v in dist['jdk_builds'][version].items()
                                             if k != 'production_classes'}
    sums = dict(line.split('  ', 1)[::-1] for line in (root / 'dist/SHA256SUMS.txt').read_text().splitlines())
    assert sums == dist['distribution_assets'] and len(sums) == 13
    for name, digest in sums.items():
        if not name.endswith('.jar'):
            assert hashlib.sha256((root / 'dist' / name).read_bytes()).hexdigest() == digest
    assert sums['StarGenesis.jar'] == summary['builds']['21']['plugin_sha256']
    assert sums['StarGenesis-Integrations-SDK.jar'] == summary['builds']['21']['sdk_sha256']
    bom = json.loads((root / 'dist/bom.json').read_text())
    assert len(bom['components']) == summary['sbom_components']
    assert bom['metadata']['component']['version'] == '4.0.0'
    assert {c['name']: c['version'] for c in bom['components'] if c.get('group') == 'dev.stargenesis'} == dist['sbom_modules']
    sys.path.insert(0, str(root))
    from review_etcd import review_store, review_read
    expected = json.loads((root / 'independent-etcd-review.json').read_text())
    for version in ['21', '25']:
        base = root / ('java' + version)
        assert review_store(base / 'arena-cluster-store') == expected['java' + version + '-store']
        assert review_read(base / 'arena-cluster-read-fence') == expected['java' + version + '-read']
    exercise = json.loads((root / 'distribution-exercise.json').read_text())
    assert exercise['passed'] and len(exercise['design_examples']) == 6
    assert exercise['altered_review_rejected'] and exercise['review_signature_verified']
    assert len(exercise['commands']) == 18
    assert [row['exit_code'] for row in exercise['commands']].count(1) == 1
    assert all(row['exit_code'] in [0, 1] for row in exercise['commands'])
    return {'consistent': True, 'manifest_files': len(names), 'java_tests_per_jdk': 870,
            'node_tests_per_jdk': 135, 'python_tests_per_jdk': 24, 'etcd_checks_per_jdk': 23,
            'distribution_assets': 14, 'sbom_components': len(bom['components']),
            'scope': 'Offline raw XML/log, source-version mutation, checksum and independent etcd-state review. '
                     'JAR byte/class comparisons and process exit observations remain recorded local checks; '
                     'binaries are not part of this evidence archive.'}


if __name__ == '__main__':
    print(json.dumps(review_archive(sys.argv[1]), indent=2))
