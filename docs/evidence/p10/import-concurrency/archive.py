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
destination = root / 'docs/evidence/p10/import-concurrency'
assert not destination.exists()
matrix = read(work / 'matrix.json')
assert matrix['passed'] and matrix['exactTestCasesMatchAcrossJdks'] and matrix['completeDefaultSuiteSourceInventory']
labels = ['before-21', 'before-corrected-21', 'focused-21', 'focused-current-21'] + [Path(row['result']).parts[0] for row in matrix['batches']]
inputs = read(work / 'focused-current-21/source-hashes.json')
assert inputs == builder.build_input_hashes(root)
tracked = set(subprocess.check_output(['git', 'ls-files', '-z'], cwd=root).decode().split('\0'))
# The new test need not have been staged yet when archiving.
tracked.add('stargenesis-paper/src/test/java/dev/stargenesis/paper/design/SignedDesignPackageStoreConcurrencyTest.java')
historical = {name: value for name, value in inputs.items() if name not in tracked}
assert set(historical) == {'stargenesis-paper/hs_err_pid23208.log', 'stargenesis-sim/hs_err_pid18784.log'}
previous_inputs = read(root / 'docs/evidence/p9/diagnostic-worker/full-21/source-hashes.json')
assert all(previous_inputs[name] == value for name, value in historical.items())
results = {}
failures = {}
for label in labels:
    result = read(work / label / 'result.json')
    assert result['sourceUnchanged']
    hashes = read(work / label / 'source-hashes.json')
    assert builder.build_input_hashes(work / label / 'source') == hashes
    if label == 'before-21':
        assert not result['passed'] and result['tests'] == dict(tests=3, failures=0, errors=3, skipped=0)
    elif label == 'before-corrected-21':
        assert not result['passed'] and result['tests'] == dict(tests=3, failures=3, errors=0, skipped=0)
    elif label == 'focused-21':
        assert result['passed'] and result['exitCode'] == 0
        assert set(hashes) == set(inputs)
        assert {name for name in inputs if hashes[name] != inputs[name]} == {'.gitattributes'}
    else:
        assert result['passed'] and result['exitCode'] == 0 and hashes == inputs
    reports = list((work / label / 'reports').rglob('TEST-*.xml'))
    assert len(reports) == result['reports']
    assert {key: sum(int(ET.parse(path).getroot().get(key, '0')) for path in reports)
            for key in ('tests', 'failures', 'errors', 'skipped')} == result['tests']
    results[label] = result
    failures[label] = [dict(test=case.get('classname') + '.' + case.get('name'),
                           kind=node.tag, message=node.get('message'))
                       for path in reports for case in ET.parse(path).getroot().findall('testcase')
                       for node in list(case) if node.tag in ('failure', 'error')]
destination.mkdir(parents=True)
for label in labels:
    target = destination / label
    target.mkdir()
    for name in ('result.json', 'maven.log', 'source-hashes.json'): shutil.copy2(work / label / name, target / name)
    with zipfile.ZipFile(target / 'reports.zip', 'x', zipfile.ZIP_DEFLATED) as archive:
        for path in sorted((work / label / 'reports').rglob('TEST-*.xml')):
            archive.write(path, path.relative_to(work / label / 'reports').as_posix())
    with zipfile.ZipFile(target / 'sources.zip', 'x', zipfile.ZIP_DEFLATED) as archive:
        for name in read(work / label / 'source-hashes.json'): archive.write(work / label / 'source' / name, name)
for name in ('validate.py', 'run_when_available.py', 'matrix.py', 'continue_matrix.py', 'matrix.json', 'archive.py', 'verify.py', 'admission.jsonl'):
    shutil.copy2(work / name, destination / name)
compression = read(work / 'compression.json')
assert compression['passed']
with zipfile.ZipFile(destination / 'compression.zip', 'x', zipfile.ZIP_DEFLATED) as archive:
    for name in ('compression.json', 'compress_completed.py'): archive.write(work / name, name)
boundary = subprocess.run([sys.executable, str(root / 'scripts/check_boundaries.py')], cwd=root, capture_output=True)
assert boundary.returncode == 0
(destination / 'boundaries.log').write_bytes(boundary.stdout + boundary.stderr)
changed = ['stargenesis-paper/src/main/java/dev/stargenesis/paper/design/SignedDesignPackageStore.java',
           'stargenesis-paper/src/test/java/dev/stargenesis/paper/design/SignedDesignPackageStoreConcurrencyTest.java']
patch = subprocess.check_output(['git', 'diff', 'HEAD', '--', changed[0]], cwd=root)
(destination / 'production.patch').write_bytes(patch)
summary = dict(schemaVersion=1, recordedAt=datetime.now(timezone.utc).isoformat(),
               baseCommit=subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=root, text=True).strip(),
               unitChecksPassed=True, phaseGatesPassed=False, newTests=12, sourceInputs=len(inputs),
               trackedSourceInputs=len(inputs) - len(historical), historicalDiagnosticInputs=historical,
               inputNote='Existing snapshot copier also captures2 ignored JVM diagnostics already present in the prior P9 evidence. They are not compiler inputs or part of this Git commit;309 tracked inputs match the index using declared line-ending filters. The original311-file test snapshots are preserved.',
               java=matrix['java'], focused=dict(result='focused-current-21/result.json', tests=results['focused-current-21']['tests'],
                                               reports=results['focused-current-21']['reports']),
               archivedReports=sum(row['reports'] for row in results.values()), failures=failures,
               resourceRecovery=dict(method='NTFS compression of completed local test directories, no deletion',
                                     files=sum(row['files'] for row in compression['folders']),
                                     allBeforeAfterHashesEqual=True, evidence='compression.zip',
                                     freeBefore=compression['freeBefore'], freeAfter=compression['freeAfter']),
               implementation=changed,
               behavior=['Shared imports root JVM/OS directory lock covers inbox/trust validation, identity/quota decisions and atomic publication; list/load participate in the same lock',
                         'Independent stores cannot replace another signed identity or exceed the per-owner64-import budget; owners retain separate private data',
                         'Identical signed content returns the first envelope and manifest without rewriting, including post-publication failure retry',
                         'Queued operations validate current inbox and trust; publication failures release the lock and uncommitted temp bytes can be retried',
                         'Schema-v1 manifests, host-derived ID paths, signature verification and per-read trust checks remain unchanged'],
               reproduction='Before implementation change, a package-private writer seam preserves production write behavior. Initial new test fixture omitted canonical sealing and failed3 setup checks; corrected fixture reproduces3 real concurrent-import failures. Both raw runs retained. First34-test focused pass predates evidence .gitattributes addition; strict input equality rejected it as final matrix baseline, then focused-current-21 repeated on all current inputs.',
               scope='Windows real local files, Ed25519 ephemeral keys and controlled two-thread independent-store contention. Five base modules on Java21/25 in eight fresh serial192MiB batches,1000MiB physical/commit admission and no other Java at admission. Current source test inventory and exact case identities verified; all successful JVMs exited0. Module boundaries passed.',
               limits=['Publisher trust is a checked snapshot, not an atomic revocation lease: a previously verified in-flight writer may commit after revoke, but subsequent load/list/reimport rejects the stored package',
                       'The root import directory lock serializes owners and uses blocking filesystem locks; no cancellation or server latency guarantee is added',
                       'Lock exclusion covers cooperating stores; no new network-filesystem, adversarial out-of-band mutation or multi-process signed-import acceptance was run',
                       'Actual servers, optional bridges, candidate/SBOM, real trust roots, authorized asset delivery, human and formal release acceptance remain deferred'])
(destination / 'summary.json').write_text(json.dumps(summary, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
manifest = {path.relative_to(destination).as_posix(): dict(bytes=path.stat().st_size, sha256=builder.sha256(path))
            for path in sorted(destination.rglob('*')) if path.is_file()}
(destination / 'manifest.json').write_text(json.dumps(dict(files=manifest), indent=2) + '\n')
print(json.dumps(dict(files=len(manifest), reports=summary['archivedReports'], sourceInputs=len(inputs),
                      bytes=sum(row['bytes'] for row in manifest.values()), focused=summary['focused'])))
