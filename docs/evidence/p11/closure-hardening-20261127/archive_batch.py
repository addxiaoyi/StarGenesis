from datetime import datetime, timezone
from pathlib import Path
import hashlib
import json
import shutil
import subprocess
import zipfile

root = Path(__file__).resolve().parents[2]
work = Path(__file__).resolve().parent
archive = root / 'docs/evidence/p11/closure-hardening-20261127'
assert not archive.exists(), 'Evidence must use a fresh destination'

def read(path):
    return json.loads(path.read_text(encoding='utf-8'))

def sha(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()

builds = {version: read(work / f'full-java{version}/offline-result.json') for version in ('21', '25')}
for version, result in builds.items():
    assert result['testsPassed'] and result['sourceUnchanged'] and result['tests']['tests'] == 727
    assert not result['passed'] and not result['sbomGenerated']
    hashes = read(work / f'full-java{version}/source-hashes.json')
    assert all(sha(root / name) == expected for name, expected in hashes.items())
    for name, artifact in result['artifacts'].items():
        assert sha(work / f'full-java{version}' / name) == artifact['sha256']
pipeline = {mode: read(work / f'p11-{mode}/result.json') for mode in ('sbom', 'refresh', 'candidate')}
assert all(result['passed'] for result in pipeline.values())
probes = read(work / 'probes/summary.json')
assert probes['passed'] and len(probes['runs']) == 10
runtime_paths = {kind: work / (f'rotation-{kind}-retry' if (work / f'rotation-{kind}-retry/attempt.json').is_file()
                              else f'rotation-{kind}') for kind in ('paper', 'folia')}
runtime = {kind: read(path / 'attempt.json') for kind, path in runtime_paths.items()}
assert all('endedAt' in result or 'notStarted' in result for result in runtime.values())
final_sources = read(work / 'p11-refresh/source-hashes.json')
assert all(sha(root / name) == expected for name, expected in final_sources.items())

archive.mkdir(parents=True)
for name in ('focused-before', 'focused-after-java21', 'archive-observation-before', 'focused-final-java21',
             'full-java21', 'full-java25', 'p11-sbom', 'p11-refresh', 'p11-candidate', 'probes'):
    shutil.copytree(work / name, archive / name)
for path in work.iterdir():
    if path.is_file() and path.suffix in ('.py', '.log'):
        shutil.copy2(path, archive / path.name)
for source in sorted(work.glob('rotation-*')):
    if not source.is_dir():
        continue
    destination = archive / source.name
    destination.mkdir()
    for name in ('attempt.json', 'harness.log'):
        if (source / name).is_file():
            shutil.copy2(source / name, destination / name)
    for name in ('sources', 'server/radio-rotation-evidence'):
        if (source / name).is_dir():
            shutil.copytree(source / name, destination / name)
    # World data, server libraries and third-party executables stay in the isolated work directory.

with zipfile.ZipFile(archive / 'final-sources.zip', 'x', zipfile.ZIP_DEFLATED) as bundle:
    for name, expected in final_sources.items():
        assert sha(root / name) == expected
        bundle.write(root / name, name)
    for name in ('.gitattributes', '.github/workflows/verify.yml', 'docs/PHASE_STATUS.md', 'docs/DEVELOPMENT_PLAN.md',
                 'docs/RADIO_JOURNAL_ROTATION.md', 'docs/SETTLEMENT_PROVIDER_CONTRACT.md', 'docs/RELEASE_CANDIDATE_BUILD.md'):
        bundle.write(root / name, name)

candidate = read(work / 'p11-candidate/candidate-evidence.json')
refresh = read(work / 'p11-refresh/evidence/summary.json')
summary = {
    'schemaVersion': 1, 'date': '2026-11-27', 'archivedAt': datetime.now(timezone.utc).isoformat(),
    'sourceHead': subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=root, text=True).strip(),
    'workingTreeIncludedChanges': True,
    'automatedBuildChecksPassed': True, 'phaseGatesPassed': False,
    'acceptance': 'User deferred human, real provider, operational trust-root and official release acceptance. Automated development verification continued.',
    'java': {version: {'tests': result['tests'], 'reports': result['reports'],
                       'testsPassed': True, 'offlinePipelinePassed': False,
                       'result': f'full-java{version}/offline-result.json'} for version, result in builds.items()},
    'offlineFailure': 'Both Maven runs passed all tests but offline mode skipped CycloneDX. The original launcher failed to copy the missing SBOM. Its failure remains recorded; a separate online Java 25 SBOM invocation follows without changing the built JARs.',
    'separateAggregateSbom': {'result': 'p11-sbom/result.json', **pipeline['sbom']['sbom']},
    'actualBuildOnlyRun': {'result': 'p11-refresh/result.json', 'summary': 'p11-refresh/evidence/summary.json',
                           'tests': refresh['build']['tests'], 'components': refresh['sbom']['components'],
                           'serverSkipped': refresh['serverSmoke']['skipped']},
    'isolatedCandidate': {'version': candidate['version'], 'tests': candidate['tests'],
                          'profiles': candidate['profiles'], 'signed': candidate['signed'],
                          'sourceTreeSha256': candidate['sourceTreeSha256'], 'artifact': candidate['artifact'],
                          'evidence': 'p11-candidate/candidate-evidence.json'},
    'probes': {'passed': probes['passed'], 'runs': len(probes['runs']), 'summary': 'probes/summary.json'},
    'scriptRegressions': {'pythonTests': 82, 'nodeTests': 10,
                           'pythonLog': 'python-regression.log', 'nodeLog': 'node-regression.log',
                           'importPathNote': 'The final sibling-module path bootstrap was added after the 82-test run. The seven refresh tests and actual refresh CLI subsequently passed.'},
    'p4RuntimeDevelopmentChecks': {kind: {'passed': result['passed'], 'attempt': runtime_paths[kind].name + '/attempt.json',
                                         'notStarted': result.get('notStarted'), 'exitCode': result.get('exitCode')}
                                  for kind, result in runtime.items()},
    'reproducedFailures': [
        {'file': 'builder-before.log', 'finding': 'Valid plugin-version scalar styles were rejected.'},
        {'file': 'evidence-before.log', 'finding': 'Build-only mode boundaries and scope were incomplete.'},
        {'file': 'focused-before/maven.log', 'finding': 'Provider fault switches were not wired to the test double.'},
        {'file': 'archive-observation-before/maven.log', 'finding': 'Archive parse failure allowed a fresh writer to adopt a later manifest.'}],
    'sourceEvidence': 'Final code and script bytes are in final-sources.zip and checked against p11-refresh/source-hashes.json. Earlier failing runs retain their logs and source hashes where captured; they are not mislabeled as the final source snapshot.',
    'scope': 'Local Java/Python/Node checks, bounded signing and multi-process probes, isolated unsigned base candidate and automated server development checks only. No real assets, production capacity, human acceptance, official signing or deployment.',
    'historicalRuntimeFailure': {'file': 'docs/evidence/p4/journal-rotation-server/summary.json',
                                  'sha256': sha(root / 'docs/evidence/p4/journal-rotation-server/summary.json')},
}
(archive / 'summary.json').write_text(json.dumps(summary, indent=2, ensure_ascii=False) + '\n', encoding='utf-8')
manifest = {path.relative_to(archive).as_posix(): {'sha256': sha(path), 'bytes': path.stat().st_size}
            for path in sorted(archive.rglob('*')) if path.is_file()}
(archive / 'manifest.json').write_text(json.dumps({'files': manifest}, indent=2) + '\n')
assert all(sha(archive / name) == entry['sha256'] and (archive / name).stat().st_size == entry['bytes']
           for name, entry in manifest.items())
print(json.dumps({'archive': str(archive), 'files': len(manifest),
                  'bytes': sum(entry['bytes'] for entry in manifest.values()),
                  'automatedBuildChecksPassed': True, 'phaseGatesPassed': False}, indent=2))
