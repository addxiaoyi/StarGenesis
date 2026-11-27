from pathlib import Path
import argparse
import hashlib
import json
import xml.etree.ElementTree as ET
import zipfile

parser = argparse.ArgumentParser()
parser.add_argument('--directory', required=True, type=Path)
args = parser.parse_args()
archive = args.directory.resolve()

def read(path):
    return json.loads(path.read_text(encoding='utf-8'))

def sha(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()

def totals(directory):
    reports = list(directory.glob('TEST-*.xml'))
    return {'reports': len(reports), **{key: sum(int(ET.parse(path).getroot().get(key, '0')) for path in reports)
                                      for key in ('tests', 'failures', 'errors', 'skipped')}}

manifest = read(archive / 'manifest.json')['files']
actual = {path.relative_to(archive).as_posix() for path in archive.rglob('*') if path.is_file()}
assert actual == set(manifest) | {'manifest.json'}
for name, record in manifest.items():
    path = archive / name
    assert sha(path) == record['sha256'] and path.stat().st_size == record['bytes'], name
summary = read(archive / 'summary.json')
assert summary['phaseGatesPassed'] is False
for version in ('21', '25'):
    directory = archive / f'full-java{version}'
    result = read(directory / 'offline-result.json')
    assert totals(directory) == {'reports': 92, 'tests': 727, 'failures': 0, 'errors': 0, 'skipped': 0}
    assert result['testsPassed'] and not result['passed'] and not result['sbomGenerated']
    for name, record in result['artifacts'].items():
        assert sha(directory / name) == record['sha256']
refresh = read(archive / 'p11-refresh/evidence/summary.json')
assert totals(archive / 'p11-refresh') == refresh['build']['tests']
assert refresh['serverSmoke']['skipped'] is True
assert sha(archive / 'full-java21/stargenesis-paper-4.0.0-SNAPSHOT.jar') == refresh['build']['paperArtifactSha256']
candidate = read(archive / 'p11-candidate/candidate-evidence.json')
assert totals(archive / 'p11-candidate/reports') == candidate['tests']
assert candidate['signed'] is False and candidate['profiles'] == []
assert read(archive / 'p11-candidate/capture-result.json')['passed']
assert sha(archive / 'p11-candidate/candidate' / ('StarGenesis-' + candidate['version'] + '.jar')) == candidate['artifact']['sha256']
assert sha(archive / 'p11-candidate/candidate/sbom.json') == candidate['sbom']['sha256']
with zipfile.ZipFile(archive / 'final-sources.zip') as bundle:
    assert bundle.testzip() is None
    for name, expected in read(archive / 'p11-refresh/source-hashes.json').items():
        assert hashlib.sha256(bundle.read(name)).hexdigest() == expected, name
probes = read(archive / 'probes/summary.json')
assert probes['passed'] and len(probes['runs']) == 10 and all(run['passed'] for run in probes['runs'])
for kind, runtime in summary['p4RuntimeDevelopmentChecks'].items():
    attempt_path = archive / runtime['attempt']
    attempt = read(attempt_path)
    assert attempt['phaseGatePassed'] is False
    if not attempt['passed']:
        assert attempt.get('notStarted') or attempt.get('exitCode') != 0
        continue
    assert attempt['sourceUnchanged'] and attempt['inputsUnchanged']
    for name, expected in attempt['sourceHashes'].items():
        assert sha(attempt_path.parent / 'sources' / (name + '.txt')) == expected
    directory = attempt_path.parent / 'server/radio-rotation-evidence'
    result = read(directory / 'result.json')
    assert result['passed'] and [run['phase'] for run in result['runs']] == ['prepare', 'rotate', 'verify']
    for run in result['runs']:
        assert run['validatedShutdownJournal'] and run['server']['passed']
        assert run['server']['plugin_sha256'] == refresh['build']['paperArtifactSha256']
        assert run['server']['server_sha256'] == result['inputs']['serverSha256']
    for name, record in result['artifacts'].items():
        assert sha(directory / name) == record['sha256']
print(json.dumps({'passed': True, 'filesVerified': len(manifest), 'phaseGatesPassed': False,
                  'javaTestsPerJdk': 727, 'buildOnlyTests': refresh['build']['testsPassed'],
                  'candidateTests': candidate['tests']['tests'], 'probes': 10,
                  'runtime': {kind: result['passed'] for kind, result in summary['p4RuntimeDevelopmentChecks'].items()}}, indent=2))
