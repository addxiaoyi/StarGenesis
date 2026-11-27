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

def read(path): return json.loads(path.read_text(encoding='utf-8-sig'))

destination = root / 'docs/evidence/p9/review-worker'
assert not destination.exists()
expected = {'focused-21a': (21, 0, 1), 'retirement-21': (1, 1, 1),
            'focused-21': (178, 0, 16), 'full-21': (802, 0, 99), 'full-25': (802, 0, 99),
            'admission-21': (1, 1, 1), 'focused-final-21': (179, 0, 16),
            'final-21': (803, 0, 99), 'final-25': (803, 0, 99)}
results = {label: read(work / label / 'result.json') for label in expected}
failed = {}
for label, (tests, failures, count) in expected.items():
    row = results[label]
    assert row['tests'] == {'tests': tests, 'failures': failures, 'errors': 0, 'skipped': 0}, (label, row)
    assert row['reports'] == count and row['sourceUnchanged'] and row['passed'] == (failures == 0)
    assert builder.build_input_hashes(work / label / 'source') == read(work / label / 'source-hashes.json')
    reports = list((work / label / 'reports').rglob('TEST-*.xml'))
    assert len(reports) == count
    assert {key: sum(int(ET.parse(p).getroot().get(key, '0')) for p in reports)
            for key in ('tests', 'failures', 'errors', 'skipped')} == row['tests']
    failed[label] = [case.get('classname') + '.' + case.get('name') for p in reports
                     for case in ET.parse(p).getroot().findall('testcase') if case.find('failure') is not None]
hashes = read(work / 'final-21/source-hashes.json')
assert hashes == read(work / 'final-25/source-hashes.json') == read(work / 'focused-final-21/source-hashes.json') == builder.build_input_hashes(root)
assert read(work / 'full-21/source-hashes.json') == read(work / 'full-25/source-hashes.json') == read(work / 'focused-21/source-hashes.json')
assert len(hashes) == 308

destination.mkdir(parents=True)
for label in expected:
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
    'change': 'Add an unregistered Paper review service: bounded serial worker and per-check entity-scheduler permission handoff, request cancellation and honest completion/lease lifetime across shutdown.',
    'newTests': 23,
    'java': {version: {'result': label + '/result.json', 'tests': results[label]['tests'], 'reports': results[label]['reports']}
             for version, label in (('21', 'final-21'), ('25', 'final-25'))},
    'focused': {'result': 'focused-final-21/result.json', 'tests': 179, 'reports': 16},
    'intermediateRuns': [{'result': label + '/result.json', 'tests': results[label]['tests'],
                          'note': 'Passed before the final admission permission check and its regression were added.'}
                         for label in ('focused-21', 'full-21', 'full-25')],
    'initialDraft': {'result': 'focused-21a/result.json', 'tests': 21, 'passed': True},
    'reproduction': {'result': 'retirement-21/result.json', 'tests': 1, 'failures': 1, 'failedTests': failed['retirement-21'],
                     'note': 'Additional test against the first new service implementation: scheduler retirement after callback completion but before dispatch returns was ignored, allowing reconciliation to commit. Fixed by checking retirement before publishing/accepting the grant. This was a new-draft defect, not a pre-existing registered entry point.'},
    'admissionReproduction': {'result': 'admission-21/result.json', 'tests': 1, 'failures': 1, 'failedTests': failed['admission-21'],
                             'note': 'The new submit API accepted a player without permission, only denying after background file access. The player policy now checks live permission/session during construction on the owning region, before queue admission; existing coordinator checks still revalidate later.'},
    'sourceInputs': len(hashes),
    'checks': ['Actual file reconciliation and committed-review retry; Player/Server reads on a dedicated region thread, provider/repository calls on a separate serial worker, no asset apply',
               'Bounded queue rejection, queued cancellation without saga access, wrong region/reviewer/tick/plugin admission; denied/offline/replaced sessions reject before queueing or filesystem access',
               'Permission timeout, already-running late callback, duplicate callback, scheduler retirement/null/exception/linkage failure and wrong-thread dispatch',
               'Disconnect, replacement Player identity, plugin disable and permission revoke before/after provider query',
               'Worker interruption preserves the interrupt flag; shutdown wakes permission waits and completes cancelled queued jobs',
               'Uncooperative provider keeps the result pending and directory lease held through bounded shutdown; reopening only succeeds after worker termination',
               'Cancellation while waiting for a real saga lock rejects before reading; cancellation inside commit returns actual committed success',
               'Read-only completion view, invalid shutdown duration, self-shutdown rejection and cancellation before scheduler handle publication'],
    'scope': 'Windows Java21/25 tests from fresh isolated copies of all five base modules, serial offline Maven test with forkCount=0. Actual local files/locks, controlled dedicated region thread and Bukkit scheduler/interface proxies; no live Paper or Folia server.',
    'limits': ['Service factory exists but no runtime instance, command or provider registration was added; production settlement remains disabled',
               'Permission timeout bounds worker waits/check acceptance, not arbitrary blocking code inside a provider, filesystem, scheduler method or permission callback',
               'Cancellation is cooperative. It can race between the last cancellation check and file commit; running work keeps its result pending and directory leased until actual termination, and a successful commit is reported as success',
               'Completion continuations can run inline on worker/cancel/shutdown callers; they must stay short and schedule player feedback on the owning region',
               'Authorization remains a boundary check, not an atomic lease; transient revocation/restoration between checks is not detected',
               'No real asset provider, trusted migration, operator assignment, actual scheduler acceptance, optional bridges, candidate/SBOM, human or formal release acceptance in this batch']
}
(destination / 'summary.json').write_text(json.dumps(summary, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
manifest = {p.relative_to(destination).as_posix(): {'bytes': p.stat().st_size, 'sha256': builder.sha256(p)}
            for p in sorted(destination.rglob('*')) if p.is_file()}
(destination / 'manifest.json').write_text(json.dumps({'files': manifest}, indent=2) + '\n', encoding='utf-8')
print(json.dumps({'files': len(manifest), 'sourceInputs': len(hashes), 'reports': sum(row['reports'] for row in results.values()),
                  'bytes': sum(row['bytes'] for row in manifest.values()), 'summary': str(destination / 'summary.json')}))
