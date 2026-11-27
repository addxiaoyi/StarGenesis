from datetime import datetime, timezone
from pathlib import Path
import json
import shutil
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile

root = Path(__file__).resolve().parents[2]
work = Path(__file__).resolve().parent
sys.path.insert(0, str(root / 'scripts'))
import build_release_candidate as builder

def read(path): return json.loads(path.read_text(encoding='utf-8'))

destination = root / 'docs/evidence/p9/file-lock'
assert not destination.exists()
labels = ('before-21', 'before-21b', 'focused-21', 'full-21', 'focused-21b', 'full-21b', 'full-25')
results = {label: read(work / label / 'result.json') for label in labels}
assert all(row['sourceUnchanged'] for row in results.values())
for label, failures in (('before-21', 6), ('before-21b', 5)):
    assert not results[label]['passed'] and results[label]['exitCode'] == 1
    assert results[label]['tests'] == {'tests': 12, 'failures': failures, 'errors': 0, 'skipped': 0}
    assert results[label]['reports'] == 1
assert results['focused-21']['passed']
assert results['focused-21']['tests'] == {'tests': 131, 'failures': 0, 'errors': 0, 'skipped': 0}
assert results['focused-21']['reports'] == 13
assert results['full-21']['tests'] == {'tests': 755, 'failures': 0, 'errors': 1, 'skipped': 0}
assert not results['full-21']['passed'] and results['full-21']['reports'] == 96
assert results['focused-21b']['passed']
assert results['focused-21b']['tests'] == {'tests': 136, 'failures': 0, 'errors': 0, 'skipped': 0}
assert results['focused-21b']['reports'] == 14
for label in ('full-21b', 'full-25'):
    assert results[label]['passed']
    assert results[label]['tests'] == {'tests': 755, 'failures': 0, 'errors': 0, 'skipped': 0}
    assert results[label]['reports'] == 96
hashes = read(work / 'full-21b/source-hashes.json')
assert hashes == read(work / 'full-25/source-hashes.json') == read(work / 'focused-21b/source-hashes.json') == builder.build_input_hashes(root)
production = 'stargenesis-paper/src/main/java/dev/stargenesis/paper/settlement/FileSettlementSagaRepository.java'
arena_test = 'stargenesis-paper/src/test/java/dev/stargenesis/paper/arena/ArenaMatchCompatibilityTest.java'
for label in ('before-21', 'before-21b'):
    assert (work / label / 'source' / production).read_bytes() == subprocess.check_output(['git', 'show', 'HEAD:' + production], cwd=root)
for label in ('before-21b', 'focused-21'):
    earlier = read(work / label / 'source-hashes.json')
    assert {name for name in set(hashes) | set(earlier) if hashes.get(name) != earlier.get(name)} == {'.gitattributes', production, arena_test}
earlier = read(work / 'full-21/source-hashes.json')
assert {name for name in set(hashes) | set(earlier) if hashes.get(name) != earlier.get(name)} == {arena_test}
for label in labels:
    assert builder.build_input_hashes(work / label / 'source') == read(work / label / 'source-hashes.json')
    reports = list((work / label / 'reports').rglob('TEST-*.xml'))
    assert len(reports) == results[label]['reports']
    assert {key: sum(int(ET.parse(p).getroot().get(key, '0')) for p in reports)
            for key in ('tests', 'failures', 'errors', 'skipped')} == results[label]['tests']

destination.mkdir(parents=True)
for label in labels:
    target = destination / label
    target.mkdir()
    for name in ('result.json', 'maven.log', 'source-hashes.json'):
        shutil.copy2(work / label / name, target / name)
    with zipfile.ZipFile(target / 'reports.zip', 'x', zipfile.ZIP_DEFLATED) as archive:
        for path in sorted((work / label / 'reports').rglob('TEST-*.xml')):
            archive.write(path, path.relative_to(work / label / 'reports').as_posix())
    with zipfile.ZipFile(target / 'sources.zip', 'x', zipfile.ZIP_DEFLATED) as archive:
        for name in read(work / label / 'source-hashes.json'):
            archive.write(work / label / 'source' / name, name)
for name in ('validate.py', 'continue_matrix.py', 'run_when_available.py', 'archive.py', 'verify.py', 'admission.jsonl'):
    shutil.copy2(work / name, destination / name)
shutil.copy2(root / '.work/settlement-diagnostics/validate.py', destination / 'initial-validate.py')
boundary = subprocess.run([sys.executable, 'scripts/check_boundaries.py'], cwd=root, capture_output=True, check=True)
(destination / 'boundaries.log').write_bytes(boundary.stdout + boundary.stderr)
failed_report = next((work / 'before-21b/reports').rglob('TEST-*.xml'))
summary = {
    'schemaVersion': 1, 'recordedAt': datetime.now(timezone.utc).isoformat(),
    'sourceHead': subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=root, text=True).strip(),
    'workingTreeIncludedChanges': True, 'unitChecksPassed': True, 'phaseGatesPassed': False,
    'change': 'Coordinate the whole settlement operation by canonical storage directory and exact saga UUID across classloaders; reject foreign same-thread nesting before opening a descriptor; preserve independence across colliding UUID hashes and distinct directories.',
    'newTests': 12,
    'java': {version: {'result': label + '/result.json', 'tests': results[label]['tests'], 'reports': results[label]['reports']}
             for version, label in (('21', 'full-21b'), ('25', 'full-25'))},
    'focused': {'result': 'focused-21b/result.json', 'tests': 136, 'reports': 14,
                'note': 'All settlement tests plus the five Arena compatibility tests; final source inputs match both full JDK runs.'},
    'reproduction': {'result': 'before-21b/result.json', 'tests': 12, 'failures': 5,
                     'failedTests': [case.get('name') for case in ET.parse(failed_report).getroot().findall('testcase') if case.find('failure') is not None],
                     'note': 'Production repository matched sourceHead. Four behavioral failures plus one exposed exception-contract failure. On local Windows the independent-process OS-lock preservation case also passed before the fix; no reproduced POSIX lock-loss claim.'},
    'earlierRun': {'result': 'before-21/result.json',
                   'note': 'Six failures in the first test draft. The OS-lock test initially stopped at a redundant exception-type assertion. That check was removed from this case so it actually reached the independent-process observation; the dedicated exception-contract test remains.'},
    'earlierFocused': {'result': 'focused-21/result.json', 'tests': 131,
                       'note': 'Passed before moving monitor allocation inside the ownership cleanup scope and adding the evidence attributes entry; also precedes the Arena sparse-fixture correction.'},
    'earlierFull': {'result': 'full-21/result.json', 'tests': results['full-21']['tests'],
                    'note': 'Not passed: the existing Arena aggregate-byte fixture failed at RandomAccessFile.setLength with a Windows disk-space IOException. All 12 new lock tests passed. Original source and reports retained; this run does not count as full validation.'},
    'testFixtureChange': 'ArenaMatchCompatibilityTest now requests CREATE_NEW/WRITE/SPARSE and writes the final byte instead of RandomAccessFile.setLength. Each logical 8 MiB length is asserted, and all original 64 MiB catalog/projected-write checks remain. Runner now checks disk admission and gives each new run its own temporary directory.',
    'runnerVersions': {'initial-validate.py': ['before-21', 'before-21b', 'focused-21', 'full-21'],
                       'validate.py': ['focused-21b', 'full-21b', 'full-25']},
    'checks': ['Foreign-classloader same-saga contender waits until the whole operation returns',
               'Same-runtime canonical alias reentry and different-saga/storage rejection',
               'Foreign same-thread same/different-saga rejection before callbacks and new lock-file creation',
               'Colliding UUID hashes and same UUID in distinct directories remain independent',
               'RuntimeException, Error, invalid lock-file recovery and missing-root rejection',
               'Independent JVM holds off until normal or exceptional operation exit, including after rejected foreign reentry',
               'Existing settlement lifecycle, recovery, review, authority-binding and read-only diagnostic regressions'],
    'scope': 'Local Windows Java21/25 unit tests of all five base modules from fresh isolated source copies; bounded serial offline Maven with forkCount=0. Separate JVM fixtures use the OS lock directly and need no packaged plugin or provider.',
    'limits': ['Alias test uses Windows case aliases locally; the non-Windows parent-symlink branch was not run in this batch',
               'This is not Paper/Folia plugin reload acceptance or a Linux/POSIX lock-loss reproduction',
               'Lock protocol requires cooperating writers, stable lock files/storage and JVM properties; no network filesystem, multi-host or bounded-latency guarantee',
               'Mixed old/new plugin versions are not certified to coordinate across classloaders',
               'No real asset provider, review authorizer, execution command or trusted migration added',
               'No optional bridge tests, candidate build, SBOM, server run, human or formal release acceptance in this batch']
}
(destination / 'summary.json').write_text(json.dumps(summary, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
manifest = {p.relative_to(destination).as_posix(): {'bytes': p.stat().st_size, 'sha256': builder.sha256(p)}
            for p in sorted(destination.rglob('*')) if p.is_file()}
(destination / 'manifest.json').write_text(json.dumps({'files': manifest}, indent=2) + '\n', encoding='utf-8')
print(json.dumps({'files': len(manifest), 'sourceInputs': len(hashes), 'reports': sum(row['reports'] for row in results.values()),
                  'bytes': sum(row['bytes'] for row in manifest.values()), 'summary': str(destination / 'summary.json')}))
