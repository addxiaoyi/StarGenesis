"""Read-only verification of archived sources, executed cases, and original test reports."""
from collections import Counter
from pathlib import Path
import hashlib
import json
import re
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile

root = next(p for p in Path(__file__).resolve().parents if (p / 'scripts/build_release_candidate.py').is_file())
out = root / 'docs/evidence/p11/unit-closure-20261129'
staged = '--staged' in sys.argv
read = lambda p: json.loads(p.read_text(encoding='utf-8-sig'))
sha = lambda data: hashlib.sha256(data).hexdigest()
norm = lambda data: data.replace(b'\r\n', b'\n')
manifest = read(out / 'manifest.json')
assert {p.relative_to(out).as_posix() for p in out.rglob('*') if p.is_file()} == set(manifest) | {'manifest.json'}
for name in [*manifest, 'manifest.json']:
    data = (out / name).read_bytes()
    if name in manifest:
        assert manifest[name] == dict(bytes=len(data), sha256=sha(data)), name
    if staged:
        assert subprocess.check_output(['git', 'show', ':' + (out / name).relative_to(root).as_posix()], cwd=root) == data
plan = read(out / 'plan.json')
inputs = read(out / 'source-hashes.json')
assert inputs == plan['sourceHashes'] and len(inputs) == 416
for name, digest in inputs.items():
    data = (root / name).read_bytes()
    assert sha(data) == digest, name
    if staged:
        assert norm(subprocess.check_output(['git', 'show', ':' + name], cwd=root)) == norm(data), name
origins = read(out / 'focused-origin-hashes.json')
for name, digest in {**plan['priorReportArchives'], **origins}.items():
    assert sha((root / name).read_bytes()) == digest, name
expected = Counter(map(tuple, plan['expectedCases']))
baseline = Counter()
def parse(z, names):
    cases = Counter()
    for name in names:
        suite = ET.fromstring(z.read(name))
        entries = suite.findall('testcase')
        assert len(entries) == int(suite.get('tests'))
        assert not any(int(suite.get(k, '0')) for k in ('failures', 'errors', 'skipped'))
        for c in entries:
            assert c.get('classname') and c.get('name')
            assert not any(c.find(t) is not None for t in ('failure', 'error', 'skipped', 'flakyFailure', 'flakyError', 'rerunFailure', 'rerunError'))
            cases[(c.get('classname'), c.get('name').removesuffix('()'))] += 1
    assert all(n == 1 for n in cases.values())
    return cases
for name in plan['priorReportArchives']:
    with zipfile.ZipFile(root / name) as z:
        baseline.update(parse(z, z.namelist()))
assert baseline == Counter(map(tuple, plan['baselineCases'])) and len(baseline) == 1568
assert baseline <= expected and len(expected) == 1809 and all(n == 1 for n in expected.values())
candidate_baseline = read(out / 'candidate-baseline.json')
assert candidate_baseline['passed'] and set(candidate_baseline['java']) == {'21', '25'}
for jdk, record in candidate_baseline['java'].items():
    assert Counter(map(tuple, record['cases'])) == expected and record['sourceInputs'] == inputs
    assert record['allProfiles'] == dict(reports=141, tests=1809, failures=0, errors=0, skipped=0)
    assert len(record['sourceArchives']) == 24
    for name, digest in record['sourceArchives'].items():
        assert sha((root / name).read_bytes()) == digest, name
inventory = {}
modules = set(path.split('/')[0] for path in plan['inventory'].values())
for module in modules:
    for path in (root / module / 'src/test/java').rglob('*.java'):
        if path.stem.startswith('Test') or path.stem.endswith(('Test', 'Tests', 'TestCase')):
            package = re.search(r'^package\s+([^;]+);', path.read_text(encoding='utf-8'), re.M).group(1)
            inventory[package + '.' + path.stem] = path.relative_to(root).as_posix()
assert inventory == plan['inventory'] and len(inventory) == 141
raw_count = 0
for jdk in ('21', '25'):
    completed = read(out / f'complete-{jdk}.json')
    runtime = read(out / f'runtime-{jdk}.json')
    assert completed['passed'] and completed['runtimeSha256'] == sha((out / f'runtime-{jdk}.json').read_bytes())
    assert runtime['sourceInputs'] == inputs
    prior = root / runtime['resolvedClasspathMetadata']
    assert sha(prior.read_bytes()) == runtime['resolvedClasspathMetadataSha256']
    old = read(prior)
    assert runtime['dependencySha256'] == old['dependencySha256']
    assert all(old['sourceInputs'][n] == h for n, h in inputs.items() if n.endswith('pom.xml'))
    focus = root / runtime['focusedEvidence']
    assert sha((focus / 'result.json').read_bytes()) == runtime['focusedResultSha256']
    assert read(focus / 'source-hashes.json') == inputs
    with zipfile.ZipFile(focus / 'source.zip') as z:
        assert {n:sha(z.read(n)) for n in z.namelist()} == inputs
    with zipfile.ZipFile(focus / 'compiled.zip') as z:
        assert {n:sha(z.read(n)) for n in z.namelist()} == runtime['compiledOutputs']
    with zipfile.ZipFile(focus / 'reports.zip') as z:
        cases = parse(z, z.namelist())
        raw_count += len(z.namelist())
    assert len(cases) == 743 and {c[0] for c in cases} == set(plan['focused'])
    for batch in completed['batches']:
        folder = out / batch['label']
        result = read(folder / 'result.json')
        assert sha((folder / 'result.json').read_bytes()) == batch['resultSha256']
        assert result['passed'] and result['exitCode'] == 0 and result['sourceHashes'] == inputs
        assert result['sourceUnchanged'] and result['compiledUnchanged'] and result['dependenciesUnchanged']
        assert result['runtimeSha256'] == completed['runtimeSha256']
        with zipfile.ZipFile(folder / 'reports.zip') as z:
            assert {n:sha(z.read(n)) for n in z.namelist()} == result['reportSha256']
            actual = parse(z, z.namelist())
            raw_count += len(z.namelist())
        assert actual == Counter(map(tuple, result['cases']))
        assert {c[0] for c in actual} == set(batch['classes']) == set(result['classes'])
        assert result['tests'] == batch['tests'] == dict(tests=len(actual), failures=0, errors=0, skipped=0)
        admission, guard = result['admission'], result['resourceGuard']
        assert admission['ready'] and admission['stableSamples'] >= 3 and admission['otherJavaProcesses'] == 0
        assert min(admission['physicalMiB'], admission['commitMiB']) >= 1000 and admission['diskMiB'] >= 1024
        assert not guard['aborted'] and min(guard['minimumPhysicalMiB'], guard['minimumCommitMiB']) >= 384 and guard['minimumFreeDiskMiB'] >= 256
        assert not (cases & actual)
        cases.update(actual)
    assert cases == expected == Counter(map(tuple, completed['cases']))
    assert {c[0] for c in cases} == set(inventory)
    assert completed['tests'] == dict(tests=1809, failures=0, errors=0, skipped=0) and completed['classes'] == 141
summary = read(out / 'summary.json')
assert summary['passed'] and summary['sourceInputs'] == 416 and summary['originalReports'] == raw_count == 142
assert summary['previousCompleteCasesPreserved'] == 1568 and summary['additionalCases'] == 241
default_classes = {name for name, path in inventory.items() if path.split('/')[0] not in ('stargenesis-helstera', 'stargenesis-craftengine', 'stargenesis-cookery')}
assert len(default_classes) == summary['defaultSubsetClasses'] == 136
assert sum(n for (name, _), n in expected.items() if name in default_classes) == summary['defaultSubsetTests'] == 1692
audit = read(out / 'plugin-entrypoint-gap.json')
for name, digest in audit['readSourceHashes'].items():
    assert sha((root / name).read_bytes()) == digest, name
phase_map = read(out / 'phase-map.json')['phases']
mapped = [c for p in phase_map.values() for c in p.get('classes', [])]
assert len(mapped) == len(set(mapped)) == 141 and set(mapped) == set(inventory)
for phase in phase_map.values():
    for p in phase['sources']:
        assert (root / p).exists(), p
    if 'classes' in phase:
        assert phase['expectedTests'] == sum(n for (c, _), n in cases.items() if c in phase['classes'])
scripts = read(out / 'script-units/result.json')
assert scripts['passed'] and scripts['python']['tests'] == 112 and scripts['python']['skipped'] == 0 and scripts['boundariesExitCode'] == 0
assert summary['pythonTests'] == 112 and summary['nodeTests'] == 10
for name, digest in scripts['sourceSha256'].items():
    assert sha((root / name).read_bytes()) == digest, name
lines = (out / 'script-units/node.log').read_text().splitlines()
assert all(line in lines for line in ('# tests 10', '# pass 10', '# fail 0', '# cancelled 0', '# skipped 0', '# todo 0'))
print(json.dumps(dict(passed=True, testsPerJdk=1809, classesPerJdk=141, originalReports=raw_count,
                     previousCasesPreserved=1568, newCases=241, python=112, node=10, staged=staged)))
