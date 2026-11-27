from pathlib import Path
import hashlib
import json
import sys
import zipfile
import xml.etree.ElementTree as ET

root = Path(__file__).resolve().parents[2]
work = Path(__file__).resolve().parent
sys.path.insert(0, str(root / 'scripts'))
import build_release_candidate as builder

def read(path):
    return json.loads(path.read_text(encoding='utf-8'))

records = {}
for label in ('first', 'second'):
    output = work / label
    attempt = read(output / 'attempt.json')
    assert attempt['passed'] and attempt['sourceUnchanged']
    record = read(output / 'candidate-evidence.json')
    assert record['version'] == '4.0.0-rc.6' and record['signed'] is False
    assert record['profiles'] == list(builder.PROFILES)
    assert record['tests'] == {'reports': 93, 'tests': 738, 'failures': 0, 'errors': 0, 'skipped': 0}
    reports = list((output / 'reports').rglob('TEST-*.xml'))
    assert len(reports) == 93
    for key in ('tests', 'failures', 'errors', 'skipped'):
        assert sum(int(ET.parse(path).getroot().get(key, '0')) for path in reports) == record['tests'][key]
    assert record['inputVerification']['passed'] is True
    assert record['inputVerification']['checkedAfter'] == ['dependencyPreparation', 'build']
    original = read(output / 'source-hashes.json')
    assert builder.build_input_hashes(root, tuple(builder.PROFILES)) == original
    with zipfile.ZipFile(output / 'candidate-sources.zip') as archive:
        assert archive.testzip() is None
        for prefix, hashes in (('before-version', original), ('built-version', record['inputVerification']['versionedInputHashes'])):
            for name, expected in hashes.items():
                assert hashlib.sha256(archive.read(prefix + '/' + name)).hexdigest() == expected
    for entry in [*record['artifacts'].values(), record['sbom']]:
        assert builder.sha256(root / entry['file']) == entry['sha256']
    for provider, entry in record['dependencyPreparation'].items():
        for name, expected in entry['files'].items():
            assert builder.sha256(root / entry['directory'] / name) == expected
        assert entry['preparation']['sourceLockSha256'] == builder.sha256(root / 'scripts' / f'{provider}-api-lock.json')
    assert record['dependencyPreparation']['cookery']['preparation']['tests']['tests'] == 28
    helstera = record['dependencyPreparation']['helstera']['preparation']
    assert helstera['tests']['tests'] + sum(row['tests'] for row in helstera['runtimeTests'].values()) == 330
    records[label] = record
first, second = records['first'], records['second']
assert first['sourceTreeSha256'] == second['sourceTreeSha256']
assert first['inputVerification']['versionedInputHashes'] == second['inputVerification']['versionedInputHashes']
assert first['sbom']['sha256'] == second['sbom']['sha256']
assert first['artifacts'].keys() == second['artifacts'].keys()
assert all(first['artifacts'][name]['sha256'] == second['artifacts'][name]['sha256'] for name in first['artifacts'])
result = {'passed': True, 'version': first['version'], 'testsPerBuild': first['tests'],
          'sourceTreeSha256': first['sourceTreeSha256'], 'sbomSha256': first['sbom']['sha256'],
          'artifacts': {name: record['sha256'] for name, record in first['artifacts'].items()},
          'scope': 'Two independent Java21 builds, each prepares three locked actual APIs and passes source checks; local bytes only, not official signing, deployment, production or human acceptance.'}
(work / 'reproducibility.json').write_text(json.dumps(result, indent=2) + '\n')
print(json.dumps(result, indent=2))
