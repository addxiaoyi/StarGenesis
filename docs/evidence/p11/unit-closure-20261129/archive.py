"""Archive complete current unit results without relabeling earlier execution evidence."""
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
read = lambda p: json.loads(p.read_text(encoding='utf-8-sig'))
sha = lambda p: hashlib.sha256(p.read_bytes()).hexdigest()
def save(p, value):
    p.write_text(json.dumps(value, indent=2) + '\n', encoding='utf-8')

plan = read(work / 'plan.json')
assert builder.build_input_hashes(root, tuple(builder.PROFILES)) == plan['sourceHashes']
expected = Counter(map(tuple, plan['expectedCases']))
assert sum(expected.values()) == 1809 and all(n == 1 for n in expected.values())
scripts = read(work / 'script-units/result.json')
assert scripts['passed'] and scripts['python']['tests'] == 112 and scripts['python']['skipped'] == 0
assert scripts['boundariesExitCode'] == 0
node_lines = (work / 'script-units/node.log').read_text().splitlines()
assert all(line in node_lines for line in ('# tests 10', '# pass 10', '# fail 0', '# skipped 0', '# cancelled 0', '# todo 0'))
for name, digest in scripts['sourceSha256'].items():
    assert sha(root / name) == digest
for name, digest in plan['priorReportArchives'].items():
    assert sha(root / name) == digest

origin_files = {}
java = {}
raw_reports = 0
guards = []
for jdk in ('21', '25'):
    completed = read(work / f'complete-{jdk}.json')
    runtime = read(work / f'runtime-{jdk}.json')
    assert completed['passed'] and Counter(map(tuple, completed['cases'])) == expected
    assert completed['tests'] == dict(tests=1809, failures=0, errors=0, skipped=0) and completed['classes'] == 141
    assert runtime['sourceInputs'] == plan['sourceHashes'] and completed['runtimeSha256'] == sha(work / f'runtime-{jdk}.json')
    assert all(sha(Path(runtime['source']) / n) == h for n, h in runtime['compiledOutputs'].items())
    assert all(sha(Path(n)) == h for n, h in runtime['dependencySha256'].items())
    focus = root / runtime['focusedEvidence']
    assert sha(focus / 'result.json') == runtime['focusedResultSha256']
    for p in focus.iterdir():
        if p.is_file():
            origin_files[p.relative_to(root).as_posix()] = sha(p)
    focus_result = read(focus / 'result.json')
    assert focus_result['passed'] and focus_result['tests']['tests'] == 743
    guards.append(focus_result['resourceGuard'])
    raw_reports += focus_result['reports']
    for batch in completed['batches']:
        folder = work / batch['label']
        result = read(folder / 'result.json')
        assert result['passed'] and sha(folder / 'result.json') == batch['resultSha256']
        assert result['sourceHashes'] == plan['sourceHashes']
        assert result['sourceUnchanged'] and result['compiledUnchanged'] and result['dependenciesUnchanged']
        for name, digest in result['reportSha256'].items():
            assert sha(folder / 'reports' / name) == digest
        raw_reports += len(result['reportSha256'])
        guards.append(result['resourceGuard'])
    java[jdk] = dict(tests=completed['tests'], classes=completed['classes'], focusedTests=743,
                     newlyExecutedCases=1066, newSerialBatches=len(completed['batches']),
                     compiledFiles=len(runtime['compiledOutputs']), dependencyJars=len(runtime['dependencySha256']))
assert all(not g['aborted'] for g in guards)
out = root / 'docs/evidence/p11/unit-closure-20261129'
out.mkdir(parents=True, exist_ok=False)
(out / '.gitattributes').write_text('* -text -whitespace\n')
for name in ('run.py', 'archive.py', 'verify.py', 'script_units.py', 'drive.py', 'plan.json', 'phase-map.json',
             'runtime-21.json', 'runtime-25.json', 'complete-21.json', 'complete-25.json', 'build-admission.jsonl'):
    shutil.copy2(work / name, out / name)
shutil.copy2(root / '.work/rc6-build/safety.py', out / 'safety.py')
shutil.copy2(root / '.work/phase-engineering-audit/plugin-entrypoint-gap.json', out / 'plugin-entrypoint-gap.json')
script_dir = out / 'script-units'
script_dir.mkdir()
for name in ('result.json', 'python.log', 'node.log', 'boundaries.log'):
    shutil.copy2(work / 'script-units' / name, script_dir / name)
for jdk in ('21', '25'):
    for batch in read(work / f'complete-{jdk}.json')['batches']:
        src, dst = work / batch['label'], out / batch['label']
        dst.mkdir()
        for name in ('result.json', 'junit.log'):
            shutil.copy2(src / name, dst / name)
        with zipfile.ZipFile(dst / 'reports.zip', 'x', zipfile.ZIP_DEFLATED) as z:
            for p in sorted((src / 'reports').glob('TEST-*.xml')):
                z.write(p, p.name)
save(out / 'source-hashes.json', plan['sourceHashes'])
save(out / 'focused-origin-hashes.json', origin_files)
baseline = dict(passed=True, java={})
for jdk in ('21', '25'):
    completed = read(work / f'complete-{jdk}.json')
    runtime = read(work / f'runtime-{jdk}.json')
    archives = {name:digest for name, digest in origin_files.items()
                if f'/final-{jdk}/' in name and name.endswith('.zip')}
    for batch in completed['batches']:
        archive = out / batch['label'] / 'reports.zip'
        archives[archive.relative_to(root).as_posix()] = sha(archive)
    baseline['java'][jdk] = dict(cases=completed['cases'],
        allProfiles=dict(reports=141, tests=1809, failures=0, errors=0, skipped=0),
        sourceArchives=archives, sourceInputs=runtime['sourceInputs'])
save(out / 'candidate-baseline.json', baseline)
default_modules = set(builder.selected_modules(()))
default_classes = {n for n, path in plan['inventory'].items() if path.split('/')[0] in default_modules}
summary = dict(recordedAt=datetime.now(timezone.utc).isoformat(), passed=True,
               baseCommit=subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=root, text=True).strip(),
               sourceInputs=len(plan['sourceHashes']), java=java,
               defaultSubsetTests=sum(n for (cls, _), n in expected.items() if cls in default_classes),
               defaultSubsetClasses=len(default_classes), previousCompleteCasesPreserved=len(plan['baselineCases']),
               additionalCases=sum((expected - Counter(map(tuple, plan['baselineCases']))).values()),
               originalReports=raw_reports, pythonTests=112, nodeTests=10,
               minimumPhysicalMiB=min(g['minimumPhysicalMiB'] for g in guards),
               minimumCommitMiB=min(g['minimumCommitMiB'] for g in guards),
               minimumDiskMiB=min(g['minimumFreeDiskMiB'] for g in guards),
               limits=[
                   'Each JDK independently compiles eight modules from the same 416 current inputs in the P1 command-lifecycle run. Its 743 current cases/50 classes are retained once; the remaining 1066 cases/91 classes run in 21 serial JUnit batches per JDK. All 141 standard source test classes and all 1809 expected cases are accounted for exactly once.',
                   'The 1568-case historical full matrix supplies only the baseline case inventory and Maven-resolved dependency metadata. Its test results do not count as current execution. All owning POMs and 73 cached dependency JAR hashes match; standalone JUnit embedded classes are compared to the owning JUnit artifacts.',
                   'Default 1692 cases/136 classes are a subset of the eight-module matrix, not a separate five-module-only run. Optional Helstera, CraftEngine and Cookery contribute 117 cases/5 classes. Unit tests use doubles where external services are required; no actual provider or server acceptance is implied.',
                   'The phase map assigns shared tests once to avoid double counting. It maps existing implementation contracts and current test classes, not exhaustive method coverage, every possible requirement, or formal stage completion.',
                   'Maven uses 192 MiB heap/128 MiB metaspace; remaining JUnit batches use 160 MiB/96 MiB, 512 KiB stacks, SerialGC, two CPUs and at most eight classes. Three stable samples require 1000 MiB physical/commit, 1024 MiB disk and no other Java. Runtime checks stop only the owned process tree below 384 MiB memory/256 MiB disk or 1200 seconds. No resource reservation or absolute OOM guarantee.',
                   '112 Python and 10 Node script units plus the module boundary check passed. This is complete current unit coverage, not Maven verify/package, a refreshed release candidate, reproducible artifacts, production load or operational signing. Actual acceptance remains deferred by the user; no push or server work.'
               ])
save(out / 'summary.json', summary)
save(out / 'manifest.json', {p.relative_to(out).as_posix():dict(bytes=p.stat().st_size, sha256=sha(p))
                           for p in sorted(out.rglob('*')) if p.is_file()})
print(json.dumps(dict(passed=True, testsPerJdk=1809, classes=141, originalReports=raw_reports,
                     defaultTests=summary['defaultSubsetTests'], python=112, node=10)), flush=True)
