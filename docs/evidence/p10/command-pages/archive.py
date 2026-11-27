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

destination = root / 'docs/evidence/p10/command-pages'
assert not destination.exists()
matrix = read(work / 'matrix.json')
assert matrix['passed'] and matrix['exactTestCasesMatchAcrossJdks'] and matrix['completeDefaultSuiteSourceInventory']
labels = ['before-21', 'focused-21'] + [Path(row['result']).parts[0] for row in matrix['batches']]
inputs = read(work / 'focused-21/source-hashes.json')
assert inputs == builder.build_input_hashes(root)
new_files = ['stargenesis-paper/src/main/java/dev/stargenesis/paper/design/DesignCommandOutput.java',
             'stargenesis-paper/src/test/java/dev/stargenesis/paper/design/DesignCommandFixtures.java',
             'stargenesis-paper/src/test/java/dev/stargenesis/paper/design/PublisherTrustControllerTest.java',
             'stargenesis-paper/src/test/java/dev/stargenesis/paper/design/DesignImportControllerTest.java']
tracked = set(subprocess.check_output(['git', 'ls-files', '-z'], cwd=root).decode().split('\0')) | set(new_files)
historical = {name: value for name, value in inputs.items() if name not in tracked}
assert set(historical) == {'stargenesis-paper/hs_err_pid23208.log', 'stargenesis-sim/hs_err_pid18784.log'}
previous_inputs = read(root / 'docs/evidence/p10/import-concurrency/focused-current-21/source-hashes.json')
assert all(previous_inputs[name] == value for name, value in historical.items())
results = {}
failures = {}
for label in labels:
    result = read(work / label / 'result.json')
    assert result['sourceUnchanged']
    hashes = read(work / label / 'source-hashes.json')
    assert builder.build_input_hashes(work / label / 'source') == hashes
    if label == 'before-21':
        assert not result['passed'] and result['tests'] == dict(tests=6, failures=6, errors=0, skipped=0)
        assert hashes == builder.build_input_hashes(work / 'before-inputs')
    else:
        assert result['passed'] and result['exitCode'] == 0 and hashes == inputs
    reports = list((work / label / 'reports').rglob('TEST-*.xml'))
    assert len(reports) == result['reports']
    assert {key: sum(int(ET.parse(path).getroot().get(key, '0')) for path in reports)
            for key in ('tests', 'failures', 'errors', 'skipped')} == result['tests']
    results[label] = result
    failures[label] = [dict(test=case.get('classname') + '.' + case.get('name'), kind=node.tag, message=node.get('message'))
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
recovery = read(work / 'resource-recovery.json')
assert compression['passed'] and recovery['successfulTextFileChecks']['allBeforeAfterHashesEqual']
assert recovery['interruptedDirectoryPass']['terminal'] and not recovery['deletionPerformed']
with zipfile.ZipFile(destination / 'compression.zip', 'x', zipfile.ZIP_DEFLATED) as archive:
    for name in ('compression.json', 'compress_completed.py', 'compress_more.py', 'compression-text.jsonl',
                 'compress_text.py', 'resource-recovery.json', 'record_resource_recovery.py'): archive.write(work / name, name)
boundary = subprocess.run([sys.executable, str(root / 'scripts/check_boundaries.py')], cwd=root, capture_output=True)
assert boundary.returncode == 0
(destination / 'boundaries.log').write_bytes(boundary.stdout + boundary.stderr)
changed = ['stargenesis-paper/src/main/java/dev/stargenesis/paper/StarGenesisPlugin.java',
           'stargenesis-paper/src/main/java/dev/stargenesis/paper/design/PublisherTrustController.java',
           'stargenesis-paper/src/main/java/dev/stargenesis/paper/design/DesignImportController.java', *new_files]
(destination / 'production.patch').write_bytes(subprocess.check_output(['git', 'diff', 'HEAD', '--', *changed[:3]], cwd=root))
summary = dict(schemaVersion=1, recordedAt=datetime.now(timezone.utc).isoformat(),
               baseCommit=subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=root, text=True).strip(),
               unitChecksPassed=True, phaseGatesPassed=False, newTests=33, sourceInputs=len(inputs),
               trackedSourceInputs=len(inputs) - len(historical), historicalDiagnosticInputs=historical,
               inputNote='The existing copier also captures2 ignored JVM diagnostic logs from the previous evidence. They are not compiler inputs or part of this commit;313 tracked inputs are checked against Git with declared line-ending filters, and all315 captured files are preserved.',
               java=matrix['java'], focused=dict(result='focused-21/result.json', tests=results['focused-21']['tests'], reports=results['focused-21']['reports']),
               archivedReports=sum(row['reports'] for row in results.values()), failures=failures, implementation=changed,
               resourceRecovery=dict(method='NTFS compression with individually recorded success and interrupted operations; no deletion',
                                     fullyVerifiedFiles=len(compression['hashes']) + recovery['successfulTextFileChecks']['files'],
                                     textFiles=recovery['successfulTextFileChecks']['files'], interruptedDirectoryPass=True,
                                     evidence='compression.zip', freeAtRecoveryRecord=recovery['diskFree'],
                                     limit='CraftEngine directory posthash was interrupted by disk exhaustion; full equality is unproven.10 historical build artifacts/logs and80 archived evidence files match committed prior hashes. Read resource-recovery.json for exact scope.'),
               behavior=['Publisher and owner-private import lists show8 rows per page, total pages and next-page commands; maximum10 lines per request',
                         'Strict bounded page syntax is rejected before storage access; empty and out-of-range pages are explicit. Legacy4128-key trust views remain accessible on page516; private64-entry libraries on page8',
                         'Permission revalidated before every response line, including errors and successful mutation receipts; callback failures stop output and failed delivery does not replay mutations',
                         'Stored text is plain, sanitized and bounded to512 Unicode code points per output line; storage/parser error details are not relayed',
                         'Permission-aware fixed command/page completion does not query storage, enumerate publisher IDs or expose private design IDs; console only offers publisher controls',
                         'Real-file paging, owner isolation, current trust revocation, committed writes and idempotent retries preserve original records'],
               reproduction='Six regressions fail on original command behavior with only package-private Access seams extracted: each controller overproduces default list rows, discloses a result after read-time permission loss and continues sending after first-line permission loss.',
               scope='Windows actual local files, ephemeral Ed25519 keys and synchronous Bukkit sender proxies; injected read/write callbacks cover permission transitions and delivery failures. Five base modules, Java21/25 each four fresh serial192MiB batches,1000MiB physical/commit and256MiB disk admission; no other Java at each admission. Exact current testcase identities and source inventory match across JDKs; all successful JVMs exited0.',
               limits=['File reads, full-store trust/signature validation and writes remain synchronous; pagination bounds output but does not reduce disk validation cost or provide region-thread latency guarantees',
                       'Permission checks are snapshots, not an atomic authorization lease. Already sent text cannot be recalled and a successful write is retained when its response permission disappears or delivery fails',
                       'Each page is freshly read and validated; updates between page requests can shift positions. Tab completion offers only the first8 page numbers without inspecting current size',
                       'The page516 boundary is exercised with a bounded Access fixture; real-file tests cover mixed trust records, three-page order, and a64-entry import library. Existing store tests separately cover full historical revocation capacity',
                       'Actual Paper/Folia scheduler and RCON behavior, optional bridges, candidate/SBOM, real trust roots, asset delivery, human and formal acceptance remain deferred'])
(destination / 'summary.json').write_text(json.dumps(summary, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
manifest = {path.relative_to(destination).as_posix(): dict(bytes=path.stat().st_size, sha256=builder.sha256(path))
            for path in sorted(destination.rglob('*')) if path.is_file()}
(destination / 'manifest.json').write_text(json.dumps(dict(files=manifest), indent=2) + '\n')
print(json.dumps(dict(files=len(manifest), reports=summary['archivedReports'], sourceInputs=len(inputs),
                      bytes=sum(row['bytes'] for row in manifest.values()), focused=summary['focused'])))
