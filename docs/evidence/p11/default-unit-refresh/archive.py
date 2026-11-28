from collections import Counter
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
def zip_reports(target, paths, prefix):
    with zipfile.ZipFile(target, 'x', zipfile.ZIP_DEFLATED) as archive:
        for path in paths: archive.write(path, path.relative_to(prefix).as_posix())

matrix = read(work / 'matrix.json'); assert matrix['passed']
base = subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=root, text=True).strip()
assert base == json.loads((work / 'base.json').read_text())['baseCommit']
inputs = read(work / 'runtime-21.json')['sourceInputs']
assert inputs == read(work / 'runtime-25.json')['sourceInputs'] == builder.build_input_hashes(root)
assert len(inputs) == 365
previous_inputs = read(root / 'docs/evidence/p10/signed-radio-profile/source-hashes.json')
assert set(previous_inputs) == set(inputs)
changed_inputs = {name: {'before': previous_inputs[name], 'after': value}
                  for name, value in inputs.items() if value != previous_inputs[name]}
assert list(changed_inputs) == ['stargenesis-paper/src/main/java/dev/stargenesis/paper/communication/RadioAcknowledgement.java']
out = root / 'docs/evidence/p11/default-unit-refresh'
out.mkdir(parents=True, exist_ok=False)
(out / '.gitattributes').write_text('* -text -whitespace\n', encoding='utf-8', newline='\n')
raw_count = 0; report_count = 0
for row in matrix['batches']:
    src = root / row['source']; dst = out / row['label']; dst.mkdir()
    result = read(src / 'result.json'); assert result['passed'] and result['exitCode'] == 0
    assert read(src / 'source-hashes.json') == inputs
    for name in ('result.json', 'source-hashes.json'): shutil.copy2(src / name, dst / name)
    log = 'maven.log' if row['label'].startswith('focused') else 'junit.log'
    shutil.copy2(src / log, dst / log)
    reports = sorted((src / 'reports').rglob('TEST-*.xml'))
    assert len(reports) == row['reports']
    zip_reports(dst / 'reports.zip', reports, src / 'reports')
    if log == 'junit.log':
        raw = sorted((src / 'raw-reports').glob('TEST-*.xml')); assert len(raw) == 1
        zip_reports(dst / 'raw-reports.zip', raw, src / 'raw-reports')
    else: raw = reports
    raw_count += len(raw); report_count += len(reports)
assert raw_count == 64 and report_count == 248
compiled_counts = {}
dependency_counts = {}
for jdk in ('21', '25'):
    runtime = read(work / f'runtime-{jdk}.json'); source = Path(runtime['source'])
    compiled_counts[jdk] = len(runtime['compiledOutputs'])
    dependency_counts[jdk] = len(runtime['dependencySha256'])
    if jdk == '21':
        builder.verify_build_inputs(source, (), inputs)
    else:
        # The incomplete later direct run left known crash diagnostics in this historical compilation cwd.
        diagnostics = read(work / 'incomplete-diagnostics.json')
        actual = {path.relative_to(source).as_posix(): dict(sha256=sha(path), bytes=path.stat().st_size)
                  for directory in (source, *(source / module for module in builder.selected_modules(())))
                  for path in directory.iterdir() if builder.JVM_DIAGNOSTIC_NAME.fullmatch(path.name) and path.is_file()}
        assert actual == diagnostics and builder.build_input_hashes(source) == inputs
        retry_runtime = read(work / 'runtime-25-retry.json')
        assert retry_runtime['sourceInputs'] == inputs and retry_runtime['compiledOutputs'] == runtime['compiledOutputs']
        assert retry_runtime['dependencySha256'] == runtime['dependencySha256']
        builder.verify_build_inputs(Path(retry_runtime['source']), (), inputs)
        assert all(sha(Path(retry_runtime['source']) / name) == value for name, value in runtime['compiledOutputs'].items())
    assert all(sha(source / name) == value for name, value in runtime['compiledOutputs'].items())
    assert all(sha(Path(name)) == value for name, value in runtime['dependencySha256'].items())
    with zipfile.ZipFile(work / f'compiled-{jdk}.zip') as archive:
        assert len(archive.namelist()) == len(set(archive.namelist())) == len(runtime['compiledOutputs'])
        assert {n: hashlib.sha256(archive.read(n)).hexdigest() for n in archive.namelist()} == runtime['compiledOutputs']
    for name in (f'runtime-{jdk}.json', f'compiled-{jdk}.zip'): shutil.copy2(work / name, out / name)
for name in ('capture.py', 'direct.py', 'matrix.py', 'archive.py', 'verify.py', 'inventory.json', 'matrix.json', 'direct-admission.jsonl', 'prior-case-inventory.json', 'validate.py', 'run_when_available.py', 'admission.jsonl'):
    shutil.copy2(work / name, out / name)
for path in work.glob('admission-timeout-*.json'):
    shutil.copy2(path, out / path.name)
for name in ('resume_matrix.py', 'matrix-attempts.jsonl'):
    shutil.copy2(work / name, out / name)
incomplete = read(work / 'incomplete-attempt.json')
failed_out = out / incomplete['label']; failed_out.mkdir()
assert not (work / incomplete['label'] / 'raw-reports').exists() or not list((work / incomplete['label'] / 'raw-reports').glob('TEST-*.xml'))
for name, digest in incomplete['files'].items():
    path = work / incomplete['label'] / name; assert sha(path) == digest
    shutil.copy2(path, failed_out / name)
for name in ('incomplete-attempt.json', 'direct-initial.py', 'matrix-initial.py'):
    shutil.copy2(work / name, out / name)
for name in ('runtime-25-retry.json', 'prepare_retry.py', 'incomplete-diagnostics.json', 'incomplete-diagnostics.zip'):
    shutil.copy2(work / name, out / name)
with zipfile.ZipFile(out / 'source.zip', 'x', zipfile.ZIP_DEFLATED) as archive:
    for name, value in inputs.items():
        assert sha(root / name) == value; archive.write(root / name, name)
shutil.copy2(root / '.work/trust-history/core-runtime.json', out / 'historical-core-runtime.json')
checks = []
for index, command in enumerate(([sys.executable, 'scripts/check_boundaries.py'], ['git', 'diff', '--check'])):
    result = subprocess.run(command, cwd=root, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    (out / f'check-{index}.log').write_bytes(result.stdout)
    checks.append(dict(command=command, exitCode=result.returncode)); assert result.returncode == 0
previous = root / 'docs/evidence/p11/default-unit-closure'
baselines = {str((previous / row['label'] / 'reports.zip').relative_to(root)).replace('\\', '/'):
             sha(previous / row['label'] / 'reports.zip')
             for row in read(previous / 'matrix.json')['batches'] if row['jdk'] == '21'}
prior_sources = read(work / 'prior-case-inventory.json')['reportSources']
prior_hashes = {Path(name).as_posix(): sha(root / name) for name in set(prior_sources.values())}
assert compiled_counts == {'21': 699, '25': 699} and dependency_counts == {'21': 69, '25': 69}
summary = dict(recordedAt=datetime.now(timezone.utc).isoformat(), sourceCommit=base, testsPerJdk=1272, suitesPerJdk=124,
    sourceCommitRole='Base commit before the acknowledgement usage edit; exact tested inputs are in source.zip and runtime manifests.',
    changedInputsFromBase=changed_inputs,
    sourceInputs=365, compiledFilesPerJdk=compiled_counts, dependencyJarsPerJdk=dependency_counts, archivedOriginalReports=64, archivedPerClassReports=248,
    focusedTestsPerJdk=243, additionalTestsPerJdk=1029, previousFullCasesPreserved=989, casesAddedSincePreviousFull=283,
    baselineReportArchives=baselines, priorCaseReportArchives=prior_hashes, checks=checks,
    scope='Five default modules, two fresh independent JDK21/25 release21 compilations; each243-case focused Maven batch plus four serial JUnit batches for the other1029 cases. Full default unit inventory covered without rerunning the focused cases.',
    limits=[
        'This is a combined full default unit result on a single unchanged365-input snapshot,not a new full Maven lifecycle/verify/package run. No optional bridge tests,candidate,server,real provider,operator key,human acceptance,release or push.',
        'Each JDK has its own independently compiled output files,enumerated and hashed in runtime metadata. Direct batches verify their byte identity and69 dependency jars before/after execution. Core test dependencies add four jars from previous Maven metadata;owning POMs and exact dependency hashes are unchanged. Console1.11.4 embeds identical JUnit class bytes to the test dependencies.',
        '56 original focused Surefire XML plus8 original Jupiter XML are retained. Jupiter reports are separately normalized by test class,removing trailing() from zero-argument test names to compare with Surefire;all raw names and logs remain. Both JDKs match1272 exact case identities,including all989 previously full-tested cases and all1272 latest known per-class cases.',
        'Direct runs use160MiB heap/96MiB metaspace with900MiB physical+commit,256MiB disk and zero otherJava at admission. Maven compilation/focused testing used192MiB heap/128MiB metaspace with1000MiB admission. All execution is serial;resource deferrals are recorded without terminating other jobs.',
        'Only production source delta from prior signed-radio-profile is acknowledgement usage text now listing selected protocol IDs and contract alias. No test changes. Full default coverage follows many intervening engineering batches;unchanged compiled/source manifests bind every batch.',
        'Python/Node production scripts unchanged,their test suites were not rerun. Current all-profile1330/128 remains an inventory expectation only. Stage acceptance remains deferred by user.'
    ])
summary['incompleteAttempts'] = [incomplete]
summary['limits'].append('Initial JDK25 operations run emitted StackOverflowError with256KiB thread stacks and two child lock-probe JVM native-memory diagnostics,and later had no live process/session,terminal result or XML. The parent exit/termination cause is unknown and it contributes no successful tests. The first retry refused the diagnostics at input verification before Java launch. Retried the same539 cases with512KiB stacks in a fresh directory containing exact365 source inputs and699 previously compiled JDK25 files. Heap/metaspace and admission limits unchanged;added1second memory monitoring that stops only the owned test tree below256MiB available or at1200seconds. The original directory,diagnostics,log,result and runner scripts are retained.')
summary['firstTestStartedAt'] = min(read(root / row['source'] / 'result.json')['startedAt'] for row in matrix['batches'])
summary['lastTestEndedAt'] = max(read(root / row['source'] / 'result.json')['endedAt'] for row in matrix['batches'])
compression_records = [json.loads(p.read_text()) for p in work.glob('compression*-result.json')]
assert all(item['passed'] and item['noDeletion'] for item in compression_records)
summary['compressionFilesVerified'] = sum(item['filesVerified'] for item in compression_records)
summary['compressionDirectories'] = sorted({name for item in compression_records for name in item.get('directories', [item.get('directory')]) if name})
summary['compressionNote'] = 'Compressed only committed evidence and owned completed validation trees listed in compression records;all recorded sizes/hashes unchanged,no deletions. Resource thresholds retained. Free-space fluctuations not solely attributable to compression.'
with zipfile.ZipFile(out / 'compression.zip', 'x', zipfile.ZIP_DEFLATED) as archive:
    for p in work.glob('compression*'): archive.write(p,p.name)
    for name in ('compress_completed.py', 'compress_worker.py', 'compress_history.py', 'compress_older.py'): archive.write(work / name, name)
(out / 'summary.json').write_text(json.dumps(summary, indent=2) + '\n')
manifest = {p.relative_to(out).as_posix(): dict(sha256=sha(p), bytes=p.stat().st_size)
            for p in sorted(out.rglob('*')) if p.is_file()}
(out / 'manifest.json').write_text(json.dumps(manifest, indent=2) + '\n')
print(json.dumps(dict(files=len(manifest), originalReports=raw_count, perClassReports=report_count,
                      testsPerJdk=1272, suitesPerJdk=124, sourceInputs=365)))
