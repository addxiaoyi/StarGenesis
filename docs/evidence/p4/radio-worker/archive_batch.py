from datetime import datetime, timezone
from pathlib import Path
import hashlib
import json
import re
import shutil
import subprocess
import xml.etree.ElementTree as ET
import zipfile

root = Path(__file__).resolve().parents[2]
work = Path(__file__).resolve().parent
archive = root / 'docs/evidence/p4/radio-worker'
assert not archive.exists(), 'Use a fresh evidence destination'

def read(path):
    return json.loads(path.read_text(encoding='utf-8'))

def sha(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()

builds = {version: read(work / f'full-java{version}/result.json') for version in ('21', '25')}
for version, result in builds.items():
    assert result['passed'] and result['sourceUnchanged']
    assert result['tests'] == {'tests': 738, 'failures': 0, 'errors': 0, 'skipped': 0}
    reports = list((work / f'full-java{version}').glob('TEST-*.xml'))
    assert len(reports) == result['reports'] == 93
    assert sum(int(ET.parse(path).getroot().get('tests')) for path in reports) == 738
    for name, expected in read(work / f'full-java{version}/source-hashes.json').items():
        assert sha(root / name) == expected
    for name, expected in result['artifacts'].items():
        assert sha(work / f'full-java{version}' / name) == expected['sha256']
probes = read(work / 'probes/summary.json')
assert probes['passed'] and len(probes['runs']) == 10
regressions = read(work / 'script-regressions/result.json')
assert regressions['passed'] and [run['tests'] for run in regressions['runs']] == [83, 10]
assert all(sha(root / name) == expected for name, expected in regressions['sourceHashes'].items())
runtime_paths = {'paper': work / 'rotation-paper-retry', 'folia': work / 'rotation-folia-guarded'}
runtime = {kind: read(path / 'attempt.json') for kind, path in runtime_paths.items()}
assert runtime['paper']['passed']
assert runtime['folia']['passed'] is False and runtime['folia']['notStarted']
baseline = read(work / 'before-cost.json')
assert baseline['exitCode'] == 0 and sha(work / 'RadioSaveCostProbe.java') == baseline['sourceSha256']
boundary = subprocess.run([str(root / '.work/python-3.12.10/python.exe'), 'scripts/check_boundaries.py'],
                          cwd=root, capture_output=True, check=True)
(work / 'boundaries.log').write_bytes(boundary.stdout + boundary.stderr)

archive.mkdir(parents=True)
for name in ('focused-first', 'full-java21', 'full-java25', 'probes', 'script-regressions'):
    shutil.copytree(work / name, archive / name)
for path in work.iterdir():
    if path.is_file() and path.suffix in ('.py', '.java', '.log', '.json', '.jsonl'):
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

baseline_sources = ('stargenesis-paper/src/main/java/dev/stargenesis/paper/communication/RadioController.java',
                    'stargenesis-paper/src/main/java/dev/stargenesis/paper/communication/RadioService.java',
                    'stargenesis-paper/src/main/java/dev/stargenesis/paper/communication/RadioPersistence.java')
for name in baseline_sources:
    destination = archive / 'baseline-sources' / (name + '.txt')
    destination.parent.mkdir(parents=True, exist_ok=True)
    destination.write_bytes(subprocess.check_output(['git', 'show', 'HEAD:' + name], cwd=root))
baseline_manifest = {path.relative_to(work / 'before-journal').as_posix():
                     {'bytes': path.stat().st_size, 'sha256': sha(path)}
                     for path in sorted((work / 'before-journal').rglob('*')) if path.is_file()}
(archive / 'baseline-journal-manifest.json').write_text(json.dumps(baseline_manifest, indent=2) + '\n')
# Keep the small active manifest; the generated 76 MB archive fixture stays locally reproducible.
shutil.copy2(work / 'before-journal/radio-state.json', archive / 'baseline-active.json')

source_names = set(read(work / 'full-java21/source-hashes.json')) | set(regressions['sourceHashes']) | set(probes['sourceHashes'])
source_names |= {'.gitattributes', 'README.md', '.github/workflows/verify.yml',
                 *('docs/' + name for name in ('WORKER_LIFECYCLE.md', 'PLAYER_COMMAND_LIFECYCLE.md',
                  'RADIO_JOURNAL_ROTATION.md', 'PHASE_STATUS.md', 'DEVELOPMENT_PLAN.md',
                  'SERVER_LIFECYCLE_TEST.md', 'PRODUCT_CONTRACT.md'))}
final_hashes = {name: sha(root / name) for name in sorted(source_names)}
with zipfile.ZipFile(archive / 'final-sources.zip', 'x', zipfile.ZIP_DEFLATED) as bundle:
    for name in sorted(source_names):
        bundle.write(root / name, name)
(archive / 'final-source-hashes.json').write_text(json.dumps(final_hashes, indent=2) + '\n')
samples = []
for line in (work / 'before-cost.log').read_text().splitlines():
    match = re.fullmatch(r'RADIO_SAVE archives=(\d+) archiveBytes=(\d+) samplesNanos=(\[.*\])', line)
    if match:
        samples.append({'archives': int(match[1]), 'archiveBytes': int(match[2]), 'samplesNanos': json.loads(match[3])})
assert [row['archives'] for row in samples] == [0, 1, 4, 8, 16]
summary = {
    'schemaVersion': 1, 'date': '2026-11-27', 'archivedAt': datetime.now(timezone.utc).isoformat(),
    'sourceHead': subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=root, text=True).strip(),
    'workingTreeIncludedChanges': True, 'unitAndBuildChecksPassed': True,
    'automatedDevelopmentChecksPassed': False, 'runtimeChecksPassed': False, 'phaseGatesPassed': False,
    'acceptance': 'User deferred human, real provider, operational trust-root and official release acceptance.',
    'change': 'Serialize radio operations on a dedicated leased worker; bounded connection-aware admission, coalesced logical ticks and a reserved final-checkpoint slot. Keep original journal schemas, file locks and CAS.',
    'baselineSaveCost': {'result': 'before-cost.json', 'log': 'before-cost.log', 'samples': samples,
                        'scope': baseline['scope'], 'fixture': 'baseline-journal-manifest.json',
                        'fixtureBytesArchived': 'Only the active manifest is archived; reproduce full archives with RadioSaveCostProbe.java. Original generated bytes remain in .work/radio-worker/before-journal.'},
    'focused': {'tests': 110, 'reports': 13, 'result': 'focused-first/result.json',
                'scope': 'First focused pass precedes the eighth radio runtime test; final complete sources are in final-sources.zip.'},
    'java': {version: {'tests': result['tests'], 'reports': result['reports'],
                       'result': f'full-java{version}/result.json'} for version, result in builds.items()},
    'probes': {'runs': len(probes['runs']), 'result': 'probes/summary.json'},
    'scriptRegressions': {'pythonTests': 83, 'nodeTests': 10, 'result': 'script-regressions/result.json'},
    'runtime': {kind: {'passed': result['passed'], 'attempt': runtime_paths[kind].name + '/attempt.json',
                       'successfulBoots': 3 if result['passed'] else 0,
                       'automatedClients': 3 if result['passed'] else 0,
                       'hardDisconnectEachBoot': result['passed'],
                       'releasedWorkerLeasesEachBoot': 5 if result['passed'] else 0,
                       'notStarted': result.get('notStarted')} for kind, result in runtime.items()},
    'remainingRuntimeCheck': 'Folia must repeat all three boots with three clients when the host has sufficient memory. No Folia runtime pass is claimed for this batch.',
    'runtimeEarlierAttempts': [
        {'result': 'rotation-paper/attempt.json', 'outcome': 'Not started: memory admission gate.'},
        {'result': 'rotation-folia/attempt.json', 'outcome': 'Not started: memory admission gate.'},
        {'result': 'rotation-folia-retry/attempt.json',
         'outcome': 'Server enabled and stopped cleanly; Node client failed native Zone Allocation before completing the workflow. Original failure retained. Retry requires 1800 MiB physical/commit headroom and no other JVM at admission.'}],
    'scope': 'Local bounded development verification only. Startup still loads synchronously; IO cost remains proportional to retained history. Busy workers slow logical time. No production performance, force-crash, cross-region, human, real assets, official signing or deployment acceptance.',
}
(archive / 'summary.json').write_text(json.dumps(summary, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
manifest = {path.relative_to(archive).as_posix(): {'sha256': sha(path), 'bytes': path.stat().st_size}
            for path in sorted(archive.rglob('*')) if path.is_file()}
(archive / 'manifest.json').write_text(json.dumps({'files': manifest}, indent=2) + '\n')
print(json.dumps({'archive': str(archive), 'files': len(manifest), 'bytes': sum(row['bytes'] for row in manifest.values())}))
