from collections import Counter
from pathlib import Path
import hashlib, json, re, subprocess, sys, xml.etree.ElementTree as ET, zipfile
sys.dont_write_bytecode = True
root = next(p for p in Path(__file__).resolve().parents if (p / 'scripts/build_release_candidate.py').is_file())
out = root / 'docs/evidence/p11/unit-refresh-20261129'
read = lambda p: json.loads(p.read_text(encoding='utf-8-sig'))
sha = lambda b: hashlib.sha256(b).hexdigest()
summary = read(out / 'summary.json')
manifest = read(out / 'manifest.json')
assert {p.relative_to(out).as_posix() for p in out.rglob('*') if p.is_file()} == set(manifest) | {'manifest.json'}
for name, record in manifest.items():
    data = (out / name).read_bytes()
    assert len(data) == record['bytes'] and sha(data) == record['sha256']
    if '--staged' in sys.argv:
        assert subprocess.check_output(['git', 'show', ':' + (out / name).relative_to(root).as_posix()], cwd=root) == data
if '--staged' in sys.argv:
    assert subprocess.check_output(['git', 'show', ':' + (out / 'manifest.json').relative_to(root).as_posix()], cwd=root) == (out / 'manifest.json').read_bytes()
inventory = read(out / 'inventory.json')
inputs = read(out / 'runtime-21.json')['sourceInputs']
assert inputs == read(out / 'runtime-25.json')['sourceInputs'] and len(inputs) == summary['sourceInputs'] == 405
base = summary['baseCommit']
for name, digest in inputs.items():
    data = (root / name).read_bytes()
    assert sha(data) == digest
    committed = subprocess.check_output(['git', 'show', base + ':' + name], cwd=root)
    assert committed.replace(b'\r\n', b'\n') == data.replace(b'\r\n', b'\n')
    if '--staged' in sys.argv:
        assert subprocess.check_output(['git', 'show', ':' + name], cwd=root).replace(b'\r\n', b'\n') == data.replace(b'\r\n', b'\n')
current_classes = {}
for name in inputs:
    path = Path(name)
    if '/src/test/java/' not in name or path.suffix != '.java': continue
    if not (path.stem.startswith('Test') or path.stem.endswith(('Test', 'Tests', 'TestCase'))): continue
    package = re.search(r'^package\s+([^;]+);', (root / name).read_text(encoding='utf-8'), re.M).group(1)
    current_classes[package + '.' + path.stem] = name
assert current_classes == inventory['testSourceInventory'] and len(current_classes) == 134
remaining = [n for group in inventory['remainingGroups'].values() for n in group]
assert len(remaining) == len(set(remaining)) == 126
assert set(remaining).isdisjoint(inventory['focusedClasses'])
assert set(remaining) | set(inventory['focusedClasses']) == set(current_classes)
assert all(len(group) <= 8 for group in inventory['remainingGroups'].values())

def suites(path):
    with zipfile.ZipFile(path) as z:
        assert len(z.namelist()) == len(set(z.namelist()))
        return [ET.fromstring(z.read(n)) for n in z.namelist()]

def cases(ss, normalize=False):
    result = Counter()
    for suite in ss:
        for case in suite.findall('testcase'):
            name = case.get('name')
            if normalize and name.endswith('()'): name = name[:-2]
            result[(case.get('classname'), name)] += 1
    return result

baseline = read(out / 'baseline.json')
previous = Counter(tuple(c) for c in baseline['cases'])
reconstructed = Counter()
for name, digest in baseline['archives'].items():
    assert sha((root / name).read_bytes()) == digest
    reconstructed.update(cases(suites(root / name)))
assert reconstructed == previous and sum(previous.values()) == 1437
matrix = read(out / 'matrix.json')
assert matrix['passed'] and matrix['sourceUnchanged'] and matrix['exactTestCasesMatchAcrossJdks'] and matrix['completeAllProfileSuiteSourceInventory']
assert matrix['baseCommit'] == base and len(matrix['batches']) == 52
all_cases = {}
raw_reports = 0
for jdk in ('21', '25'):
    runtime_path = out / f'runtime-{jdk}.json'
    runtime = read(runtime_path)
    assert len(runtime['compiledOutputs']) == 754 and len(runtime['dependencySha256']) == 73
    metadata_path = root / runtime['resolvedClasspathMetadata']
    assert sha(metadata_path.read_bytes()) == runtime['resolvedClasspathMetadataSha256']
    old = read(metadata_path)
    assert old['dependencySha256'] == runtime['dependencySha256']
    for name, digest in runtime['unchangedPomSha256'].items(): assert old['sourceInputs'][name] == inputs[name] == digest
    for name, digest in runtime['dependencySha256'].items(): assert sha(Path(name).read_bytes()) == digest
    for name, digest in runtime['mavenEvidence'].items(): assert sha((root / name).read_bytes()) == digest
    evidence = root / f'docs/evidence/p6/storage-admission/final-{jdk}'
    assert read(evidence / 'source-hashes.json') == inputs
    assert read(evidence / 'compiled-hashes.json') == runtime['compiledOutputs']
    with zipfile.ZipFile(evidence / 'source.zip') as z:
        assert {n:sha(z.read(n)) for n in z.namelist()} == inputs
    with zipfile.ZipFile(evidence / 'compiled.zip') as z:
        assert {n:sha(z.read(n)) for n in z.namelist()} == runtime['compiledOutputs']
        modules = set()
        for name in z.namelist():
            if '/target/classes/' in name and name.endswith('.class'):
                modules.add(name.split('/')[0])
                data = z.read(name)
                assert data[:4] == bytes.fromhex('cafebabe') and int.from_bytes(data[6:8], 'big') == 65
        assert modules == {'stargenesis-' + n for n in ('api','design','sim','integrations','paper','helstera','craftengine','cookery')}
        for name, source in current_classes.items():
            assert source.split('/')[0] + '/target/test-classes/' + name.replace('.', '/') + '.class' in z.namelist()
    with zipfile.ZipFile(runtime['consoleJar']) as console:
        for row in runtime['embeddedJunitClassEquality']:
            count = 0
            with zipfile.ZipFile(row['jar']) as jar:
                for name in jar.namelist():
                    if name.endswith('.class') and not name.endswith('module-info.class'):
                        assert jar.read(name) == console.read(name); count += 1
            assert count == row['identicalClasses']
    seen = Counter(); class_names = set(); totals = dict(tests=0, failures=0, errors=0, skipped=0)
    new_batches = 0
    for batch in matrix['batches']:
        if batch['jdk'] != jdk: continue
        if batch['label'].startswith('factory-final-'):
            folder = evidence
            ss = suites(folder / 'reports.zip')
            result = read(folder / 'result.json')
            assert result['tests'] == dict(tests=68, failures=0, errors=0, skipped=0)
        else:
            new_batches += 1
            folder = out / batch['label']
            result = read(folder / 'result.json')
            assert result['compiledRuntimeSha256'] == sha(runtime_path.read_bytes())
            assert result['compiledRuntimeFile'] == runtime_path.name
            assert result['compiledOutputsUnchanged'] and result['dependenciesUnchanged']
            assert read(folder / 'source-hashes.json') == inputs
            assert result['admission']['otherJavaProcesses'] == 0 and result['admission']['stableSamples'] >= 3
            assert min(result['admission']['physicalMiB'], result['admission']['commitMiB']) >= 1000 and result['admission']['diskMiB'] >= 1024
            guard = result['resourceGuard']
            assert not guard['aborted'] and min(guard['minimumPhysicalMiB'], guard['minimumCommitMiB']) >= 384 and guard['minimumFreeDiskMiB'] >= 128
            assert '-Xmx160m' in result['javaOpts'] and '-Xss512k' in result['javaOpts'] and '-XX:MaxMetaspaceSize=96m' in result['javaOpts']
            raw = suites(folder / 'raw-reports.zip')
            assert len(raw) == result['rawReports'] == 1
            props = {p.get('name'):p.get('value') for p in raw[0].find('properties')}
            assert props['java.specification.version'] == jdk
            assert not any(c.find(n) is not None for c in raw[0].findall('testcase') for n in ('failure','error','skipped'))
            ss = suites(folder / 'reports.zip')
            assert cases(raw, normalize=True) == cases(ss)
        assert result['passed'] and result['exitCode'] == 0 and result['sourceUnchanged']
        assert {s.get('name') for s in ss} == set(batch['classNames'])
        assert class_names.isdisjoint(batch['classNames']); class_names.update(batch['classNames'])
        batch_totals = {k:sum(int(s.get(k, '0')) for s in ss) for k in totals}
        assert batch_totals == result['tests'] == batch['tests']
        for k in totals: totals[k] += batch_totals[k]
        raw_reports += batch['originalReports']
        seen.update(cases(ss))
    assert new_batches == 25 and class_names == set(current_classes)
    assert totals == dict(tests=1568, failures=0, errors=0, skipped=0) == matrix['java'][jdk]['tests']
    assert previous <= seen and sum((seen - previous).values()) == 131 and all(n == 1 for n in seen.values())
    all_cases[jdk] = seen
assert all_cases['21'] == all_cases['25'] and raw_reports == summary['originalReports'] == 66
capacity_rows = read(out / 'capacity-measurements.json')
for jdk in ('21', '25'):
    rows = [line.decode('ascii') for line in (out / f'java{jdk}-paper-root/junit.log').read_bytes().splitlines()
            if line.startswith(b'P1 default capacity:')]
    assert len(rows) == len(set(rows)) == 99 and sorted(rows) == capacity_rows[jdk]
assert capacity_rows['21'] == capacity_rows['25'] and summary['p1DefaultMeasurementsMatchAcrossJdks']
assert dict(Counter(c[0] for c in (all_cases['21'] - previous).elements())) == summary['additionalCasesByClass']
default = Counter({c:n for c,n in all_cases['21'].items() if c[0].split('.')[2] not in ('helstera','craftengine','cookery')})
assert sum(default.values()) == summary['defaultSubsetTests'] == 1451
assert len({c[0] for c in default}) == summary['defaultSubsetClasses'] == 129
script_units = read(out / 'script-units/result.json')
assert script_units['passed'] and script_units['sourceUnchanged'] and script_units['boundariesExitCode'] == 0
assert script_units['python']['tests'] == 90 and len(set(script_units['python']['cases'])) == 90
assert not any(script_units['python'][k] for k in ('failures','errors','skipped'))
assert script_units['node']['passed'] and script_units['node']['exitCode'] == 0
for name, digest in script_units['sourceSha256'].items(): assert sha((root / name).read_bytes()) == digest
for line in ('# tests 10','# pass 10','# fail 0','# cancelled 0','# skipped 0','# todo 0'):
    assert line in (out / 'script-units/node.log').read_text(encoding='utf-8').splitlines()
assert 'Ran 90 tests' in (out / 'script-units/python.log').read_text(encoding='utf-8')
print(json.dumps(dict(passed=True, files=len(manifest), sourceInputs=405, testsPerJdk=1568, classes=134, pythonTests=90, nodeTests=10)))
