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
assert base == '533098586e8cdc7b38cd38643c5f62af24a8f9e3'
inputs = read(work / 'runtime-21.json')['sourceInputs']
assert inputs == read(work / 'runtime-25.json')['sourceInputs'] == builder.build_input_hashes(root)
assert len(inputs) == 327
out = root / 'docs/evidence/p11/default-unit-closure'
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
assert raw_count == 54 and report_count == 222
for jdk in ('21', '25'):
    runtime = read(work / f'runtime-{jdk}.json'); source = Path(runtime['source'])
    builder.verify_build_inputs(source, (), inputs)
    assert all(sha(source / name) == value for name, value in runtime['compiledOutputs'].items())
    assert all(sha(Path(name)) == value for name, value in runtime['dependencySha256'].items())
    with zipfile.ZipFile(work / f'compiled-{jdk}.zip') as archive:
        assert len(archive.namelist()) == len(set(archive.namelist())) == 610
        assert {n: hashlib.sha256(archive.read(n)).hexdigest() for n in archive.namelist()} == runtime['compiledOutputs']
    for name in (f'runtime-{jdk}.json', f'compiled-{jdk}.zip'): shutil.copy2(work / name, out / name)
for name in ('capture.py', 'direct.py', 'matrix.py', 'archive.py', 'verify.py', 'inventory.json', 'matrix.json', 'direct-admission.jsonl'):
    shutil.copy2(work / name, out / name)
shutil.copy2(root / 'docs/evidence/p9/review-cancellation/source.zip', out / 'source.zip')
shutil.copy2(root / '.work/trust-history/core-runtime.json', out / 'historical-core-runtime.json')
checks = []
for index, command in enumerate(([sys.executable, 'scripts/check_boundaries.py'], ['git', 'diff', '--check'])):
    result = subprocess.run(command, cwd=root, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    (out / f'check-{index}.log').write_bytes(result.stdout)
    checks.append(dict(command=command, exitCode=result.returncode)); assert result.returncode == 0
previous = root / 'docs/evidence/p10/trust-history'
baselines = {str((previous / Path(row['result']).parent / 'reports.zip').relative_to(root)).replace('\\', '/'):
             sha(previous / Path(row['result']).parent / 'reports.zip')
             for row in read(previous / 'matrix.json')['batches'] if row['jdk'] == '21'}
summary = dict(recordedAt=datetime.now(timezone.utc).isoformat(), sourceCommit=base, testsPerJdk=989, suitesPerJdk=111,
    sourceInputs=327, compiledFilesPerJdk=610, archivedOriginalReports=54, archivedPerClassReports=222,
    focusedTestsPerJdk=274, additionalTestsPerJdk=715, previousFullCasesPreserved=917, casesAddedSincePreviousFull=72,
    baselineReportArchives=baselines, checks=checks,
    scope='Five default modules, two fresh independent JDK21/25 release21 compilations; each274-case focused Maven batch plus four serial JUnit batches for the other715 cases. Full default unit inventory covered without rerunning the focused cases.',
    limits=[
        'This is a combined full default unit result on a single unchanged327-input snapshot,not a new full Maven lifecycle/verify/package run. No optional bridge tests,candidate,server,real provider,operator key,human acceptance,release or push.',
        'Each JDK has its own610 freshly compiled output files. Direct batches verify their byte identity and69 dependency jars before/after execution. Core test dependencies add four jars from previous Maven metadata;owning POMs and exact dependency hashes are unchanged. Console1.11.4 embeds identical JUnit class bytes to the test dependencies.',
        '46 original focused Surefire XML plus8 original Jupiter XML are retained. Jupiter reports are separately normalized by test class,removing trailing() from zero-argument test names to compare with Surefire;all raw names and logs remain. Both JDKs match989 exact case identities,including all917 previously full-tested cases.',
        'Direct runs use160MiB heap/96MiB metaspace with900MiB physical+commit,256MiB disk and zero otherJava at admission. Maven compilation/focused testing used192MiB heap/128MiB metaspace with1000MiB admission. All execution is serial;resource deferrals are recorded without terminating other jobs.',
        'Initial provenance capture rejected the empty element from a trailing Maven classpath separator before any new test run. Capture was corrected to ignore that cwd marker;no source or dependency was substituted.',
        'Python/Node production scripts unchanged,their test suites were not rerun. Current all-profile1033/115 remains an inventory expectation only. Stage acceptance remains deferred by user.'
    ])
(out / 'summary.json').write_text(json.dumps(summary, indent=2) + '\n')
manifest = {p.relative_to(out).as_posix(): dict(sha256=sha(p), bytes=p.stat().st_size)
            for p in sorted(out.rglob('*')) if p.is_file()}
(out / 'manifest.json').write_text(json.dumps(manifest, indent=2) + '\n')
print(json.dumps(dict(files=len(manifest), originalReports=raw_count, perClassReports=report_count,
                      testsPerJdk=989, suitesPerJdk=111, sourceInputs=327)))
