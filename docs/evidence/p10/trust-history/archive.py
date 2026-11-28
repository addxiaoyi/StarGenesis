from datetime import datetime, timezone
from pathlib import Path
import hashlib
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
def sha(path): return hashlib.sha256(path.read_bytes()).hexdigest()

matrix = read(work / 'matrix.json')
assert matrix['passed']
inputs = read(work / 'focused-21b/source-hashes.json')
before_inputs = read(work / 'before-21/source-hashes.json')
intermediate_inputs = read(work / 'focused-21a/source-hashes.json')
implementation = read(work / 'implementation.json')
assert inputs == builder.build_input_hashes(root)
tracked = set(subprocess.check_output(['git', 'ls-files'], cwd=root, text=True).splitlines())
assert len(inputs) == 316 and set(inputs) - tracked == {'stargenesis-paper/src/test/java/dev/stargenesis/paper/design/PublisherHistoryMigrationTest.java'}
assert set(inputs) == set(before_inputs)
assert {name for name in inputs if inputs[name] != before_inputs[name]} == set(implementation['files'])
assert {name for name in inputs if inputs[name] != intermediate_inputs[name]} == {'stargenesis-paper/src/test/java/dev/stargenesis/paper/design/PublisherHistoryMigrationTest.java'}
for name, expected in implementation['files'].items(): assert sha(root / name) == expected
runtime = 'stargenesis-paper/src/main/java/dev/stargenesis/paper/design/PublisherKeyStore.java'
baseline = subprocess.check_output(['git', 'show', implementation['baseCommit'] + ':' + runtime], cwd=root)
assert baseline.replace(b'\r\n', b'\n') == (work / 'before-21/source' / runtime).read_bytes().replace(b'\r\n', b'\n')
checks = read(work / 'checks.json')
assert all(row['exitCode'] == 0 for row in checks['checks'])
out = root / 'docs/evidence/p10/trust-history'
out.mkdir(parents=True, exist_ok=False)
(out / '.gitattributes').write_text('* -text -whitespace\n', encoding='utf-8', newline='\n')
labels = ['before-21', 'focused-21a', 'focused-21b'] + [Path(row['result']).parent.as_posix() for row in matrix['batches']]
report_count = 0
original_report_count = 0
derived_report_count = 0
for label in labels:
    folder, target = work / label, out / label
    result = read(folder / 'result.json')
    expected_inputs = before_inputs if label == 'before-21' else intermediate_inputs if label == 'focused-21a' else inputs
    assert read(folder / 'source-hashes.json') == expected_inputs
    direct = 'executionMode' in result
    builder.verify_build_inputs(work / 'focused-21b/source' if direct else folder / 'source', (), expected_inputs)
    if direct:
        assert result['compiledRuntimeSha256'] == sha(work / result.get('compiledRuntimeFile', 'compiled-runtime.json'))
        assert result['compiledOutputsUnchanged'] and result['dependenciesUnchanged']
    reports = sorted((folder / 'reports').rglob('TEST-*.xml'))
    assert len(reports) == result['reports']
    totals = {key: sum(int(ET.parse(path).getroot().get(key, '0')) for path in reports)
              for key in ('tests', 'failures', 'errors', 'skipped')}
    assert totals == result['tests'] and result['sourceUnchanged']
    if label == 'before-21':
        assert not result['passed'] and result['exitCode'] == 1
        assert totals == dict(tests=1, failures=1, errors=0, skipped=0)
    elif label == 'focused-21a':
        assert not result['passed'] and result['exitCode'] == 1
        assert totals == dict(tests=116, failures=1, errors=0, skipped=0)
    else:
        assert result['passed'] and result['exitCode'] == 0
        assert not any(totals[key] for key in ('failures', 'errors', 'skipped'))
    target.mkdir()
    for name in ('result.json', 'source-hashes.json', 'junit.log' if direct else 'maven.log'): shutil.copy2(folder / name, target / name)
    with zipfile.ZipFile(target / 'reports.zip', 'x', zipfile.ZIP_DEFLATED) as archive:
        for path in reports: archive.write(path, path.relative_to(folder / 'reports').as_posix())
    report_count += len(reports)
    if direct:
        original = sorted((folder / 'raw-reports').glob('TEST-*.xml'))
        assert len(original) == result['rawReports'] == 1
        with zipfile.ZipFile(target / 'raw-reports.zip', 'x', zipfile.ZIP_DEFLATED) as archive:
            for path in original: archive.write(path, path.name)
        original_report_count += len(original)
        derived_report_count += len(reports)
    else:
        original_report_count += len(reports)
assert report_count == 222
assert original_report_count == 75 and derived_report_count == 153
discovery_failure = work/'java25-core'
failed_result = read(discovery_failure/'result.json')
assert not failed_result['passed']
assert read(discovery_failure/'source-hashes.json') == inputs
assert not list((discovery_failure/'raw-reports').glob('TEST-*.xml'))
assert 'NoClassDefFoundError: com/networknt/schema/JsonSchema' in (discovery_failure/'junit.log').read_text(encoding='utf-8')
failed_target = out/'java25-core'
failed_target.mkdir()
for name in ('result.json', 'source-hashes.json', 'junit.log'):
    shutil.copy2(discovery_failure/name, failed_target/name)
for jdk in ('21', '25'):
    rows = [row for row in matrix['batches'] if row['jdk'] == jdk]
    assert len(rows) == 4 and sum(row['tests']['tests'] for row in rows) == 917
    assert sum(row['reports'] for row in rows) == 105
for label, name, expected in (('focused-21b', 'source.zip', inputs), ('before-21', 'before-source.zip', before_inputs),
                              ('focused-21a', 'intermediate-source.zip', intermediate_inputs)):
    with zipfile.ZipFile(out / name, 'x', zipfile.ZIP_DEFLATED) as archive:
        for filename, digest in expected.items():
            path = work / label / 'source' / filename
            assert sha(path) == digest
            archive.write(path, filename)
for name in ('matrix.py', 'matrix.json', 'validate.py', 'run_when_available.py', 'archive.py', 'verify.py',
             'admission.jsonl', 'checks.json', 'check-0.log', 'implementation.json', 'compression.json', 'compression-before.json', 'compression.log',
             'direct.py', 'direct-admission.jsonl', 'compiled-runtime.json', 'compiled-outputs.zip', 'capture_compiled.py',
             'junit-console-download.json', 'matrix-compiling.py', 'matrix-maven-partial.json', 'core-runtime.json', 'capture_core.py'):
    shutil.copy2(work / name, out / name)
summary = {
    'recordedAt': datetime.now(timezone.utc).isoformat(), 'baseCommit': implementation['baseCommit'],
    'change': 'Explicit migrate-history command reserves revocation capacity for existing legacy active keys, preserving every prior revocation byte and identity. Shared store lock covers validation and atomic marker publication. Existing worker permission and result receipts handle the command.',
    'newTests':14,'focused':{'initial':{'tests':116,'reports':10,'failures':1},
                            'retry':{'tests':1,'reports':1,'failures':0},
                            'note':'Initial concurrency test timed out before entering its controlled writer while reading4096 real files. Fixture preparation/completion deadlines increased from10s to60s;100ms lock-blocking assertions retained and contender-start synchronization added. Single-case retry passed; full final917-test matrices include all focused cases.'},'java':matrix['java'],
    'oldImplementation':{'tests':1,'failures':1,'errors':0,'skipped':0,'exitCode':1,
        'scope':'Original runtime sources plus one new command-level regression. It failed because the active legacy key remained trusted after explicit migration/revocation commands.'},
    'consoleDiscoveryFailure':{'label':'java25-core','runnerExitCode':1,'jvmExitCode':None,'testReports':0,
        'scope':'Initial direct classpath only added core test-class directories to Paper dependencies; it omitted four test-scoped core dependencies. JUnit discovery failed on com.networknt.schema.JsonSchema before running tests. Preserved log and initial result; the original runner did not persist JVM exit code before asserting a report existed. The retry uses the union of recorded core Surefire test classpaths. No production or test source change.'},
    'archivedSuiteReports':report_count,'archivedOriginalReports':original_report_count,'derivedSuiteReports':derived_report_count,
    'reportFormat':'69 original Surefire XML reports plus6 original JUnit engine XML reports; the latter are also grouped into153 class reports, normalizing only a final empty () in zero-argument test names for comparison. Raw originals are retained.',
    'sourceInputs':len(inputs),'trackedSourceInputsBeforeCommit':315,
    'exactTestCasesMatchAcrossJdks':True,'completeDefaultSuiteSourceInventory':True,'sourceSha256':implementation['files'],
    'limits':[
        'Five base modules only, temporary public keys/files and Bukkit proxies. No actual server, operational trust root, candidate, optional-profile or phase acceptance.',
        'Migration freezes the original legacy history bytes plus already active key IDs/fingerprints. Total capacity is the existing identity count, at most4128. New identity admission remains4096; no records are removed or IDs reused.',
        'The v2 reserve marker is local integrity evidence, not an authenticated signature against malicious directory rewrites. Backups must preserve it with the entire trust directory. Older versions do not implement its checks and cannot read more than4096 revoked identities.',
        'Commands use current pre-storage permission snapshots. An entered write can commit after permission loss/shutdown. Re-polling receipts never executes migration twice.',
        'Java21 core/gameplay used fresh serial192MiB Maven batches with1000MiB physical/commit admission. Remaining six batches use JUnit Console1.11.4 directly,160MiB heap/96MiB metaspace,750MiB physical/commit admission,256MiB disk and no other Java at admission. Failed admission checks were not test runs.',
        'All589 compiled files/resources match three independent Java21 compilations of current316 inputs. Dependencies and compiled outputs were hashed before/after every successful direct run; JUnit embedded classes match cached5.11.4/1.11.4 dependencies. Java25 validates runtime compatibility of Java21-compiled release21 classes, not Java25 recompilation or clean verify. Core tests use four additional recorded test dependencies; Paper batches retain their original classpath.',
        'Two existing radio command test directories were NTFS compressed; all473 files retained identical hashes. No deletion. Before/after free space varies with other host work; compression evidence is archived.',
        'Module boundaries passed. Python/Node production code was unchanged; their previous suites were not rerun.',
    ],
}
(out / 'summary.json').write_text(json.dumps(summary, indent=2, ensure_ascii=False) + '\n', encoding='utf-8')
manifest = {path.relative_to(out).as_posix(): {'sha256': sha(path), 'bytes': path.stat().st_size}
            for path in sorted(out.rglob('*')) if path.is_file()}
(out / 'manifest.json').write_text(json.dumps(manifest, indent=2) + '\n', encoding='utf-8')
print(json.dumps({'files': len(manifest), 'suiteReports': report_count, 'originalReports': original_report_count, 'sourceInputs': len(inputs), 'java': matrix['java']}))
