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

destination = root / 'docs/evidence/p7/store-lock'
assert not destination.exists()
labels = ('before', 'focused-21', 'focused-21b', 'before-corrected', 'full-21', 'full-25', 'focused-25', 'full-21b', 'full-25b')
results = {label: read(work / label / 'result.json') for label in labels}
assert results['before']['tests'] == {'tests': 14, 'failures': 14, 'errors': 0, 'skipped': 0}
assert results['focused-21']['tests'] == {'tests': 64, 'failures': 1, 'errors': 0, 'skipped': 0}
assert results['before-corrected']['exitCode'] != 0
assert results['before-corrected']['tests'] == {'tests': 14, 'failures': 13, 'errors': 0, 'skipped': 0}
assert all(results[label]['passed'] for label in ('focused-21b', 'full-21', 'focused-25', 'full-21b', 'full-25b'))
assert results['focused-21b']['tests']['tests'] == 64
assert results['full-25']['tests'] == {'tests': 723, 'failures': 1, 'errors': 0, 'skipped': 0}
assert results['focused-25']['tests']['tests'] == 64
assert results['full-21b']['tests'] == results['full-25b']['tests'] == {'tests': 723, 'failures': 0, 'errors': 0, 'skipped': 0}
assert results['full-21b']['reports'] == results['full-25b']['reports'] == 93
hashes = read(work / 'full-21b/source-hashes.json')
assert hashes == read(work / 'full-25b/source-hashes.json') == builder.build_input_hashes(root)
baseline_hashes = read(work / 'before-corrected/source-hashes.json')
focused_hashes = read(work / 'focused-21b/source-hashes.json')
assert {name for name in set(baseline_hashes) | set(focused_hashes)
        if baseline_hashes.get(name) != focused_hashes.get(name)} == {
            '.gitattributes', 'stargenesis-paper/src/main/java/dev/stargenesis/paper/arena/ArenaRulesetStore.java'}
for label in labels:
    assert results[label]['sourceUnchanged']
    assert builder.build_input_hashes(work / label / 'source') == read(work / label / 'source-hashes.json')
    reports = list((work / label / 'reports').rglob('TEST-*.xml'))
    assert len(reports) == results[label]['reports']
    totals = {key: sum(int(ET.parse(p).getroot().get(key, '0')) for p in reports)
              for key in ('tests', 'failures', 'errors', 'skipped')}
    assert totals == results[label]['tests']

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
boundary = subprocess.run([sys.executable, 'scripts/check_boundaries.py'], cwd=root, capture_output=True, check=True)
(destination / 'boundaries.log').write_bytes(boundary.stdout + boundary.stderr)
summary = {
    'schemaVersion': 1, 'recordedAt': datetime.now(timezone.utc).isoformat(),
    'sourceHead': subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=root, text=True).strip(),
    'workingTreeIncludedChanges': True, 'unitChecksPassed': True, 'phaseGatesPassed': False,
    'change': 'Serialize Arena create/clone/save/submission/review decisions and publication through a shared root directory lock; preserve approved-decision recovery by the original reviewer.',
    'newTests': 14,
    'beforeFix': {'result': 'before-corrected/result.json', 'tests': results['before-corrected']['tests'],
                  'scope': 'Real local store instances with extracted atomic writer and corrected tests; 13 contention checks failed. The publication-count boundary test passed in this schedule and is not claimed as an observed old-code failure. No Paper/Folia runtime failure was reproduced.'},
    'initialAttempts': [
        {'result': 'before/result.json', 'note': 'Initial test development: 11 contention failures, two first-writer wait expirations, and one invalid stale-hash candidate. Do not count all 14 as reproduced production races.'},
        {'result': 'focused-21/result.json', 'note': '63 tests passed; one failed because the new resize fixture retained a nonempty hash. Corrected the test candidate; no production hash validation was weakened.'},
        {'result': 'full-21/result.json', 'note': 'Initial 723-test Java 21 run passed before the capacity-fixture preparation timeout adjustment.'},
        {'result': 'full-25/result.json', 'note': '722 tests passed; the 512-review-record fixture did not reach its first write within the original five-second preparation wait. Capacity tests now allow 30 seconds for preparation; contention and final-state assertions are unchanged. Final source copies were retested on both JDKs.'}
    ],
    'java': {version: {'result': 'full-' + version + 'b/result.json', 'tests': results['full-' + version + 'b']['tests'],
                       'reports': results['full-' + version + 'b']['reports']} for version in ('21', '25')},
    'focused': {'result': 'focused-25/result.json', 'tests': 64, 'reports': 7},
    'scope': 'Local Windows unit tests of all five base modules in isolated source copies; serial in-process offline Maven with bounded heap. Optional bridges, candidate packaging, SBOM and server acceptance were not run in this batch.',
    'lockingChecks': ['conflicting create/save/clone and last per-author draft slot',
                      'duplicate submission and cross-author ID reservation', 'editor revocation before submission',
                      'opposing review decisions and approving identity retention',
                      '512 review and 256 publication file budgets',
                      'original-reviewer retry waits for success or resumes after publication failure without rewriting decision'],
    'limits': ['Cooperating updated writers only; old writers and external edits are outside this protocol',
               'Approved review and published document remain two atomic files; ordinary reads are not multi-file snapshots',
               'Synchronous lock and disk waits have no hard bound; no multi-server sharing, network filesystem or production latency guarantee',
               'Real provider, operational trust root, human and formal release acceptance remain deferred by user']
}
(destination / 'summary.json').write_text(json.dumps(summary, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
manifest = {p.relative_to(destination).as_posix(): {'bytes': p.stat().st_size, 'sha256': builder.sha256(p)}
            for p in sorted(destination.rglob('*')) if p.is_file()}
(destination / 'manifest.json').write_text(json.dumps({'files': manifest}, indent=2) + '\n', encoding='utf-8')
print(json.dumps({'files': len(manifest), 'bytes': sum(row['bytes'] for row in manifest.values()), 'summary': summary}, ensure_ascii=False))
