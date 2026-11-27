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

destination = root / 'docs/evidence/p9/review-authorization'
assert not destination.exists()
labels = ('before-21', 'focused-21a', 'adapter-21', 'focused-21', 'full-21', 'full-25')
expected = {'before-21': (9, 8, 1), 'focused-21a': (49, 1, 5), 'adapter-21': (25, 1, 2),
            'focused-21': (156, 0, 15), 'full-21': (780, 0, 98), 'full-25': (780, 0, 98)}
results = {label: read(work / label / 'result.json') for label in labels}
failed = {}
for label in labels:
    row = results[label]
    tests, failures, count = expected[label]
    assert row['tests'] == {'tests': tests, 'failures': failures, 'errors': 0, 'skipped': 0}
    assert row['reports'] == count and row['sourceUnchanged'] and row['passed'] == (failures == 0)
    assert builder.build_input_hashes(work / label / 'source') == read(work / label / 'source-hashes.json')
    reports = list((work / label / 'reports').rglob('TEST-*.xml'))
    assert len(reports) == count
    assert {key: sum(int(ET.parse(p).getroot().get(key, '0')) for p in reports)
            for key in ('tests', 'failures', 'errors', 'skipped')} == row['tests']
    failed[label] = [case.get('classname') + '.' + case.get('name') for p in reports
                     for case in ET.parse(p).getroot().findall('testcase') if case.find('failure') is not None]
hashes = read(work / 'full-21/source-hashes.json')
assert hashes == read(work / 'full-25/source-hashes.json') == builder.build_input_hashes(root)
focused = read(work / 'focused-21/source-hashes.json')
assert {name for name in set(hashes) | set(focused) if hashes.get(name) != focused.get(name)} == {'.gitattributes'}
for name in ('SettlementReviewAuthorizer.java', 'SettlementReviewCoordinator.java', 'SettlementRecoveryGuard.java'):
    relative = 'stargenesis-integrations/src/main/java/dev/stargenesis/integrations/' + name
    assert (work / 'before-21/source' / relative).read_bytes() == subprocess.check_output(['git', 'show', 'HEAD:' + relative], cwd=root)
assert not (work / 'before-21/source/stargenesis-paper/src/main/java/dev/stargenesis/paper/settlement/PlayerSettlementReviewAuthorizer.java').exists()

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
for path in [*work.glob('*.compact.log'), *work.glob('storage-compression*.json')]:
    shutil.copy2(path, destination / path.name)
boundary = subprocess.run([sys.executable, 'scripts/check_boundaries.py'], cwd=root, capture_output=True, check=True)
(destination / 'boundaries.log').write_bytes(boundary.stdout + boundary.stderr)
summary = {
    'schemaVersion': 1, 'recordedAt': datetime.now(timezone.utc).isoformat(),
    'sourceHead': subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=root, text=True).strip(),
    'workingTreeIncludedChanges': True, 'unitChecksPassed': True, 'phaseGatesPassed': False,
    'change': 'Revalidate the original operator grant around every review lookup and before persistence, after provider capability callbacks. Add an explicit-permission Paper policy bound to the live player/session and owning region; execution remains unregistered.',
    'newTests': 25,
    'java': {version: {'result': label + '/result.json', 'tests': results[label]['tests'], 'reports': results[label]['reports']}
             for version, label in (('21', 'full-21'), ('25', 'full-25'))},
    'focused': {'result': 'focused-21/result.json', 'tests': 156, 'reports': 15,
                'note': 'Final production/test bytes; only the evidence attributes entry was added before full JDK runs.'},
    'reproduction': {'result': 'before-21/result.json', 'tests': 9, 'failures': 8, 'failedTests': failed['before-21'],
                     'note': 'Existing production coordinator/guard/authorizer matched sourceHead; the real file repository was used. No new Paper policy or verify API existed in this snapshot.'},
    'intermediateRuns': [
        {'result': 'focused-21a/result.json', 'tests': 49, 'failures': failed['focused-21a'],
         'note': 'Stopped in integrations before Paper tests: an old assertion required exactly two authorization calls. Changed it to require a fresh current authorization on retry, retaining provider-call, effect and history invariants.'},
        {'result': 'adapter-21/result.json', 'tests': 25, 'failures': failed['adapter-21'],
         'note': 'All 12 Paper policy tests passed. A provider capability callback revoked review authority after an early policy check but before the first asset query. Moved policy checks inside recovery inspection after capability callbacks, outside the provider-error catch.'}],
    'checks': ['Revocation during each of the three asset queries preserves exact original bytes and stops later queries',
               'Policy/evidence changes, null results, exceptions, linkage failure and explicit verifier denial fail closed',
               'Permission revocation during final binding lookup prevents history/state publication',
               'Restored authority retries the original review ID with fresh results; committed retries verify current permission without changing recorded evidence or contacting an offline provider',
               'Explicit receipt verifier validates the original grant without minting new receipts for every check',
               'Player identity forgery/self-review, default-false permission, wrong-region access, disable/close, disconnect and replacement player objects',
               'Evidence binds request/tick/pending snapshot/session; exact case strings including lone surrogates remain distinct',
               'Paper permission policy plus actual coordinator/file repository rejects mid-query revocation, retries and never applies assets'],
    'scope': 'Windows Java21/25 tests from fresh isolated copies of all five base modules. Bounded serial offline Maven test with forkCount=0; Bukkit Player/Server/Plugin proxies, not an actual server. The policy is compiled but not registered as an execution service/command.',
    'storage': {'method': 'NTFS compression of completed test directories, followed by per-file SHA256 comparison',
                'verifiedUnchangedFiles': sum(row['VerifiedUnchangedFiles'] for path in work.glob('storage-compression*.json') for row in read(path)),
                'deletedFiles': False,
                'note': 'An attempted generated-target cleanup was automatically denied. The safer compression alternative preserved all files; memory and disk admission thresholds were retained.'},
    'limits': ['Authorization verification is a boundary check, not an atomic lease with provider queries or file publication; transient revoke/restore between checks is not detected',
               'The Paper policy requires the player owning region. Bounded scheduler/worker handoff and lifecycle wiring are still required before a blocking execution entry point',
               'The digest is audit correlation, not a signature, transferable capability or operator identity proof independent of the live permission check',
               'No real provider, trusted migration, operator permission assignment, execution command or operational acceptance was added',
               'No optional bridge tests, candidate build, SBOM, Paper/Folia run, human or formal release acceptance in this batch']
}
(destination / 'summary.json').write_text(json.dumps(summary, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
manifest = {p.relative_to(destination).as_posix(): {'bytes': p.stat().st_size, 'sha256': builder.sha256(p)}
            for p in sorted(destination.rglob('*')) if p.is_file()}
(destination / 'manifest.json').write_text(json.dumps({'files': manifest}, indent=2) + '\n', encoding='utf-8')
print(json.dumps({'files': len(manifest), 'sourceInputs': len(hashes), 'reports': sum(row['reports'] for row in results.values()),
                  'bytes': sum(row['bytes'] for row in manifest.values()), 'summary': str(destination / 'summary.json')}))
