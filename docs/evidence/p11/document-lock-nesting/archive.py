from collections import Counter
from datetime import datetime, timezone
from pathlib import Path
import hashlib
import json
import re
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
def cases(suite): return Counter((c.get('classname'), c.get('name')) for c in suite.findall('testcase'))

base = read(work / 'base.json')['baseCommit']
runtime = 'stargenesis-paper/src/main/java/dev/stargenesis/paper/runtime/DocumentDirectoryLock.java'
test = 'stargenesis-paper/src/test/java/dev/stargenesis/paper/runtime/DocumentLockNestingTest.java'
inputs = read(work / 'focused-21/source-hashes.json')
before = read(work / 'before-21/source-hashes.json')
assert inputs == read(work / 'focused-25/source-hashes.json') == builder.build_input_hashes(root)
assert len(inputs) == len(before) == 319 and inputs.keys() == before.keys()
assert {name for name in inputs if inputs[name] != before[name]} == {runtime}
assert subprocess.check_output(['git', 'show', base + ':' + runtime], cwd=root).replace(b'\r\n', b'\n') == (work / 'before-21/source' / runtime).read_bytes().replace(b'\r\n', b'\n')
methods = re.findall(r'@Test\s+void\s+(\w+)\s*\(', (root / test).read_text(encoding='utf-8'))
assert len(methods) == len(set(methods)) == 4
selected = [
    'dev.stargenesis.paper.runtime.DocumentLockNestingTest',
    'dev.stargenesis.paper.runtime.DocumentDirectoryLockTest',
    'dev.stargenesis.paper.blueprint.BlueprintStoreTest',
    'dev.stargenesis.paper.blueprint.BlueprintStoreConcurrencyTest',
    'dev.stargenesis.paper.program.ProgramStoreTest',
    'dev.stargenesis.paper.program.ProgramStoreConcurrencyTest',
    'dev.stargenesis.paper.arena.ArenaRulesetStoreTest',
    'dev.stargenesis.paper.arena.ArenaRulesetStoreConcurrencyTest',
    'dev.stargenesis.paper.design.SignedDesignPackageStoreTest',
    'dev.stargenesis.paper.design.SignedDesignPackageStoreConcurrencyTest',
]
old = Counter()
for group in ('core', 'gameplay', 'communication', 'operations'):
    with zipfile.ZipFile(root / f'docs/evidence/p10/trust-history/java21-{group}/reports.zip') as archive:
        for name in archive.namelist():
            suite = ET.fromstring(archive.read(name))
            if suite.get('name') in selected:
                old.update(cases(suite))
assert sum(old.values()) == 68
checks = read(work / 'checks.json')
assert all(row['exitCode'] == 0 for row in checks['checks'])
assert checks['sourceSha256'] == {name: inputs[name] for name in (runtime, test)}
out = root / 'docs/evidence/p11/document-lock-nesting'
out.mkdir(parents=True, exist_ok=False)
(out / '.gitattributes').write_text('* -text -whitespace\n', encoding='utf-8', newline='\n')
observed = {}
reports_count = 0
for label in ('before-21', 'focused-21', 'focused-25'):
    src = work / label
    result = read(src / 'result.json')
    expected = before if label == 'before-21' else inputs
    assert read(src / 'source-hashes.json') == expected
    builder.verify_build_inputs(src / 'source', (), expected)
    reports = sorted((src / 'reports').rglob('TEST-*.xml'))
    totals = {key: 0 for key in ('tests', 'failures', 'errors', 'skipped')}
    seen = Counter()
    suites = set()
    for path in reports:
        suite = ET.parse(path).getroot()
        assert suite.get('name') not in suites
        suites.add(suite.get('name'))
        seen.update(cases(suite))
        for key in totals: totals[key] += int(suite.get(key, '0'))
    assert result['tests'] == totals and result['reports'] == len(reports) and result['sourceUnchanged']
    if label == 'before-21':
        assert totals == dict(tests=2, failures=2, errors=0, skipped=0)
        assert result['exitCode'] == 1 and not result['passed']
    else:
        assert totals == dict(tests=72, failures=0, errors=0, skipped=0)
        assert result['exitCode'] == 0 and result['passed'] and suites == set(selected)
        assert old <= seen and sum((seen - old).values()) == 4
        assert {method for cls, method in seen if cls == selected[0]} == set(methods)
    observed[label] = seen
    reports_count += len(reports)
    target = out / label
    target.mkdir()
    for name in ('result.json', 'source-hashes.json', 'maven.log'): shutil.copy2(src / name, target / name)
    with zipfile.ZipFile(target / 'reports.zip', 'x', zipfile.ZIP_DEFLATED) as archive:
        for path in reports: archive.write(path, path.relative_to(src / 'reports').as_posix())
assert observed['focused-21'] == observed['focused-25'] and observed['before-21'] <= observed['focused-21']
assert reports_count == 21
for label, name, hashes in (('before-21', 'before-source.zip', before), ('focused-21', 'source.zip', inputs)):
    with zipfile.ZipFile(out / name, 'x', zipfile.ZIP_DEFLATED) as archive:
        for n, digest in hashes.items():
            path = work / label / 'source' / n
            assert sha(path) == digest
            archive.write(path, n)
for name in ('base.json', 'checks.json', 'check-0.log', 'admission.jsonl', 'validate.py', 'run_when_available.py', 'archive.py', 'verify.py'):
    shutil.copy2(work / name, out / name)
summary = dict(recordedAt=datetime.now(timezone.utc).isoformat(), baseCommit=base, newTests=4,
               selectedSuites=selected, testsPerJdk=72, reportsPerJdk=10, archivedReports=21, sourceInputs=319,
               sourceSha256={name: inputs[name] for name in (runtime, test)}, exactTestCasesMatchAcrossJdks=True,
               oldImplementation=dict(tests=2, failures=2, errors=0, skipped=0, exitCode=1,
                   scope='Original DocumentDirectoryLock at parent commit plus final four new cases. Two selected regressions fail: foreign same-thread access admits a second directory; foreign nested access waits for another owner instead of rejecting before that monitor.'),
               change='Reserve the calling thread across classloaders before waiting for any document directory monitor or opening its descriptor. Release this reservation on every exit. Same-runtime same-directory reentry, existing striped monitors, per-directory ownership markers and .documents.lock protocol remain.',
               limits=[
                   'Both Windows Microsoft JDK21/25 independently compile five base modules and run72 relevant tests/10 suites. Original68 case identities preserved plus4 new. No fresh full default test run.',
                   'Existing DocumentDirectoryLockTest starts independent JVMs for lock lifetime checks. These Windows observations do not prove POSIX behavior or actual plugin hot reload. No Linux CI was pushed or run here.',
                   'This enforces the existing no-cross-directory-nesting contract across classloaders. It does not coordinate different lock families, protect against external lock/directory replacement, guarantee fairness, or enable mixed old/new implementations within one JVM.',
                   'Serial192MiB Maven heap/128MiB metaspace;1000MiB physical+commit,256MiB disk,no other Java process at admission. No candidate,optional bridge,server,real assets or acceptance;user deferred those.',
                   'Module boundaries passed. Python/Node production sources unchanged;their tests not rerun. Default942 tests/107 suites and optional986/111 are future inventory expectations only.',
               ])
(out / 'summary.json').write_text(json.dumps(summary, indent=2, ensure_ascii=False) + '\n', encoding='utf-8')
manifest = {path.relative_to(out).as_posix(): dict(sha256=sha(path), bytes=path.stat().st_size)
            for path in sorted(out.rglob('*')) if path.is_file()}
(out / 'manifest.json').write_text(json.dumps(manifest, indent=2) + '\n')
print(json.dumps(dict(files=len(manifest), reports=reports_count, testsPerJdk=72, newTests=4, sourceInputs=319)))
