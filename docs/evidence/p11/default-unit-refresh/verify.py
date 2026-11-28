from collections import Counter
from pathlib import Path
import hashlib
import gzip
import json
import re
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile

root = next(parent for parent in Path(__file__).resolve().parents
            if (parent / 'pom.xml').is_file() and (parent / 'scripts/build_release_candidate.py').is_file())
out = root / 'docs/evidence/p11/default-unit-refresh'
def read(path): return json.loads(path.read_text(encoding='utf-8-sig'))
def sha(data): return hashlib.sha256(data).hexdigest()
def cases(suite, normalize=False):
    return Counter((c.get('classname'), c.get('name').removesuffix('()') if normalize else c.get('name'))
                   for c in suite.findall('testcase'))
def totals(suites): return {key: sum(int(s.get(key,'0')) for s in suites) for key in ('tests','failures','errors','skipped')}

manifest = read(out / 'manifest.json'); matrix = read(out / 'matrix.json'); summary = read(out / 'summary.json')
assert matrix['passed'] and matrix['sourceUnchanged'] and matrix['completeDefaultSuiteSourceInventory']
assert {p.relative_to(out).as_posix() for p in out.rglob('*') if p.is_file()} == set(manifest) | {'manifest.json'}
for name, value in manifest.items():
    data = (out / name).read_bytes(); assert sha(data) == value['sha256'] and len(data) == value['bytes']
    if '--staged' in sys.argv:
        assert subprocess.check_output(['git', 'show', ':' + (out / name).relative_to(root).as_posix()], cwd=root) == data
if '--staged' in sys.argv:
    assert subprocess.check_output(['git', 'show', ':' + (out / 'manifest.json').relative_to(root).as_posix()], cwd=root) == (out / 'manifest.json').read_bytes()
inputs = read(out / 'runtime-21.json')['sourceInputs']; assert len(inputs) == 365
assert inputs == read(out / 'runtime-25.json')['sourceInputs']
previous_inputs = read(root / 'docs/evidence/p10/signed-radio-profile/source-hashes.json')
assert set(previous_inputs) == set(inputs)
assert summary['changedInputsFromBase'] == {
    name: {'before': previous_inputs[name], 'after': value}
    for name, value in inputs.items() if previous_inputs[name] != value}
assert set(summary['changedInputsFromBase']) == {
    'stargenesis-paper/src/main/java/dev/stargenesis/paper/communication/RadioAcknowledgement.java'}
actual_inventory = {}
for name in inputs:
    path = Path(name)
    if '/src/test/java/' not in name or path.suffix != '.java': continue
    if not (path.stem.startswith('Test') or path.stem.endswith(('Test', 'Tests', 'TestCase'))): continue
    package = re.search(r'^package\s+([^;]+);', (root / name).read_text(encoding='utf-8'), re.M).group(1)
    actual_inventory[package + '.' + path.stem] = name
assert actual_inventory == matrix['testSourceInventory'] == read(out / 'inventory.json')['testSourceInventory']
with zipfile.ZipFile(out / 'source.zip') as archive:
    assert len(archive.namelist()) == len(set(archive.namelist())) == 365
    assert {n: sha(archive.read(n)) for n in archive.namelist()} == inputs
assert all(sha((root / n).read_bytes()) == value for n, value in inputs.items())
if '--staged' in sys.argv:
    for n in inputs:
        assert subprocess.check_output(['git','show',':'+n],cwd=root).replace(b'\r\n',b'\n') == (root/n).read_bytes().replace(b'\r\n',b'\n')
historical = read(out / 'historical-core-runtime.json')
assert sha((out / 'historical-core-runtime.json').read_bytes()) == sha((root / 'docs/evidence/p10/trust-history/core-runtime.json').read_bytes())
for jdk in ('21', '25'):
    runtime = read(out / f'runtime-{jdk}.json')
    assert runtime['compiledBy'].startswith('Microsoft JDK' + jdk + ' /')
    assert len(runtime['compiledOutputs']) == summary['compiledFilesPerJdk'][jdk] == 699
    assert len(runtime['dependencySha256']) == summary['dependencyJarsPerJdk'][jdk] == 69
    assert runtime['historicalCoreMetadataSha256'] == sha((out / 'historical-core-runtime.json').read_bytes())
    assert all(inputs[n] == value == historical['sourceInputs'][n] for n,value in runtime['unchangedPomSha256'].items())
    assert len(runtime['additionalCoreTestDependencies']) == 4
    assert all(runtime['dependencySha256'][n] == historical['dependencySha256'][n] for n in runtime['additionalCoreTestDependencies'])
    assert all(sha(Path(n).read_bytes()) == value for n, value in runtime['dependencySha256'].items())
    assert runtime['compilerLogSha256'] == sha((out / f'focused-{jdk}/maven.log').read_bytes())
    assert runtime['focusedResultSha256'] == sha((out / f'focused-{jdk}/result.json').read_bytes())
    with zipfile.ZipFile(out / f'compiled-{jdk}.zip') as archive:
        assert len(archive.namelist()) == len(set(archive.namelist())) == len(runtime['compiledOutputs'])
        assert {n: sha(archive.read(n)) for n in archive.namelist()} == runtime['compiledOutputs']
    with zipfile.ZipFile(out / f'focused-{jdk}/reports.zip') as archive:
        assert all(sha(archive.read(n.split('/reports/')[1])) == value for n,value in runtime['mavenClasspathOrigins'].items())

observed = {}; raw_count = 0; per_class_count = 0
for jdk in ('21', '25'):
    seen = Counter(); suite_names = set(); java_totals = dict(tests=0, failures=0, errors=0, skipped=0)
    rows = [row for row in matrix['batches'] if row['jdk'] == jdk]; assert len(rows) == 5
    for row in rows:
        folder = out / row['label']; result = read(folder / 'result.json')
        assert result['passed'] and result['exitCode'] == 0 and result['sourceUnchanged']
        assert read(folder / 'source-hashes.json') == inputs
        with zipfile.ZipFile(folder / 'reports.zip') as archive:
            assert len(archive.namelist()) == len(set(archive.namelist())) == row['reports']
            suites = [ET.fromstring(archive.read(n)) for n in archive.namelist()]
        assert {s.get('name') for s in suites} == set(row['classNames'])
        batch_cases = Counter()
        for suite in suites:
            assert suite.get('name') not in suite_names; suite_names.add(suite.get('name'))
            batch_cases.update(cases(suite))
        batch_totals = totals(suites); assert batch_totals == result['tests'] == row['tests']
        if row['label'].startswith('focused'):
            raw_count += len(suites)
        else:
            assert result['compiledOutputsUnchanged'] and result['dependenciesUnchanged']
            assert result['compiledRuntimeSha256'] == sha((out / result['compiledRuntimeFile']).read_bytes())
            with zipfile.ZipFile(folder / 'raw-reports.zip') as archive:
                assert len(archive.namelist()) == 1
                raw = ET.fromstring(archive.read(archive.namelist()[0]))
                assert totals([raw]) == batch_totals and cases(raw, True) == batch_cases
            raw_count += 1
        per_class_count += len(suites); seen.update(batch_cases)
        for key in java_totals: java_totals[key] += batch_totals[key]
    assert suite_names == set(matrix['testSourceInventory']) and len(suite_names) == 124
    assert java_totals == matrix['java'][jdk]['tests'] == dict(tests=1272, failures=0, errors=0, skipped=0)
    observed[jdk] = seen
assert observed['21'] == observed['25'] and sum(observed['21'].values()) == 1272
baseline = Counter()
for name, value in summary['baselineReportArchives'].items():
    path = root / name; assert sha(path.read_bytes()) == value
    with zipfile.ZipFile(path) as archive:
        for member in archive.namelist(): baseline.update(cases(ET.fromstring(archive.read(member))))
assert sum(baseline.values()) == 989 and baseline <= observed['21'] and sum((observed['21'] - baseline).values()) == 283
assert raw_count == summary['archivedOriginalReports'] == 64
assert per_class_count == summary['archivedPerClassReports'] == 248
incomplete = read(out / 'incomplete-attempt.json')
assert summary['incompleteAttempts'] == [incomplete]
assert incomplete['testsVerified'] == 0 and incomplete['exitCode'] is None
for name, value in incomplete['files'].items():
    assert sha((out / incomplete['label'] / name).read_bytes()) == value
assert b'StackOverflowError' in (out / incomplete['label'] / 'junit.log').read_bytes()
failed_result = read(out / incomplete['label'] / 'result.json')
assert not failed_result['passed'] and 'exitCode' not in failed_result and 'endedAt' not in failed_result
retry = read(out / incomplete['nextAttempt'] / 'result.json')
assert retry['passed'] and retry['tests'] == dict(tests=539, failures=0, errors=0, skipped=0)
assert '-Xss256k' in failed_result['javaOpts'] and '-Xss512k' in retry['javaOpts']
assert [o.replace('-Xss256k','-Xss512k') for o in failed_result['javaOpts'] if not o.startswith('-Djava.io.tmpdir=')] == [o for o in retry['javaOpts'] if not o.startswith('-Djava.io.tmpdir=')]
assert not retry['resourceGuard']['aborted']
retry_runtime = read(out / 'runtime-25-retry.json'); original_runtime = read(out / 'runtime-25.json')
assert retry_runtime['relocation']['originalRuntimeSha256'] == sha((out / 'runtime-25.json').read_bytes())
for key in ('sourceInputs', 'compiledOutputs', 'dependencySha256'):
    assert retry_runtime[key] == original_runtime[key]
diagnostics = read(out / 'incomplete-diagnostics.json')
assert retry_runtime['relocation']['diagnosticsManifestSha256'] == sha((out / 'incomplete-diagnostics.json').read_bytes())
with zipfile.ZipFile(out / 'incomplete-diagnostics.zip') as archive:
    assert set(archive.namelist()) == set(diagnostics) and len(archive.namelist()) == 4
    for name, value in diagnostics.items():
        data = archive.read(name); assert len(data) == value['bytes'] and sha(data) == value['sha256']
        if name.endswith('.log'): assert b'insufficient memory' in data
prior = read(out / 'prior-case-inventory.json')
assert prior['sourceInputs'] == inputs
expected = Counter(tuple(case) for group in prior['priorCases'].values() for case in group)
assert expected == observed['21'] and len(actual_inventory) == 124
assert {Path(name).as_posix() for name in prior['reportSources'].values()} == set(summary['priorCaseReportArchives'])
for name, value in summary['priorCaseReportArchives'].items():
    path = root / name
    assert sha(path.read_bytes()) == value
    with zipfile.ZipFile(path) as archive:
        suites = [ET.fromstring(archive.read(member)) for member in archive.namelist()]
    for class_name, origin in prior['reportSources'].items():
        if Path(origin).as_posix() != name: continue
        matches = [suite for suite in suites if suite.get('name') == class_name]
        assert len(matches) == 1
        assert cases(matches[0]) == Counter(tuple(case) for case in prior['priorCases'][class_name])
with zipfile.ZipFile(out / 'compression.zip') as archive:
    compression = []
    for name in archive.namelist():
        if not name.endswith('-result.json'): continue
        record = json.loads(archive.read(name)); compression.append(record)
        prefix = name.removesuffix('-result.json')
        before = json.loads(gzip.decompress(archive.read(prefix + '-before.json.gz')))
        after = json.loads(gzip.decompress(archive.read(prefix + '-after.json.gz')))
        assert before == after and len(before) == record['filesVerified']
    assert all(r['passed'] and r['noDeletion'] for r in compression)
    assert sum(r['filesVerified'] for r in compression) == summary['compressionFilesVerified']
    directories = sorted({name for item in compression for name in item.get('directories', [item.get('directory')]) if name})
    assert directories == summary['compressionDirectories']
print(json.dumps(dict(passed=True, files=len(manifest), testsPerJdk=1272, suitesPerJdk=124,
                      originalReports=raw_count, perClassReports=per_class_count, sourceInputs=365)))
