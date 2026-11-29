from pathlib import Path
from collections import Counter
import hashlib, json, subprocess, sys, xml.etree.ElementTree as ET, zipfile
sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parent))
from measurements import read_measurements

root = next(p for p in Path(__file__).resolve().parents if (p / 'scripts/build_release_candidate.py').is_file())
out = root / 'docs/evidence/p1/default-capacity'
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
inputs = read(out / 'final-21/source-hashes.json')
assert inputs == read(out / 'final-25/source-hashes.json') and len(inputs) == 401
parent_path = root / summary['parentInputs']
assert sha(parent_path.read_bytes()) == summary['parentInputsSha256']
assert subprocess.check_output(['git', 'show', summary['baseCommit'] + ':' + summary['parentInputs']], cwd=root) == parent_path.read_bytes()
parent = read(parent_path)
assert len(parent) == 400 and all(inputs[n] == h for n, h in parent.items())
assert {n: h for n, h in inputs.items() if n not in parent} == summary['addedSource']
assert len(summary['addedSource']) == 1 and not summary['productionChanged']
for name, digest in inputs.items():
    data = (root / name).read_bytes()
    assert sha(data) == digest
    if '--staged' in sys.argv:
        assert subprocess.check_output(['git', 'show', ':' + name], cwd=root).replace(b'\r\n', b'\n') == data.replace(b'\r\n', b'\n')
def suites(path):
    with zipfile.ZipFile(path) as z:
        assert len(z.namelist()) == len(set(z.namelist()))
        return [ET.fromstring(z.read(n)) for n in z.namelist()]
def cases(ss):
    return Counter((c.get('classname'), c.get('name')) for s in ss for c in s.findall('testcase'))
selected = set(read(out / 'selection.json')['classes'])
assert len(selected) == 4
baseline = read(out / 'baseline.json')
previous = Counter(tuple(c) for c in baseline['cases'])
reconstructed = Counter()
for name, digest in baseline['archives'].items():
    archive = root / name
    assert sha(archive.read_bytes()) == digest
    reconstructed.update(cases(s for s in suites(archive) if s.get('name') in selected))
assert reconstructed == previous and sum(previous.values()) == 39
measurements = read(out / 'measurements.json')
all_cases = {}
for jdk in ('21', '25'):
    folder = out / ('final-' + jdk)
    assert read_measurements(folder / 'maven.log') == measurements
    result = read(folder / 'result.json')
    assert result['passed'] and result['exitCode'] == 0
    assert result['sourceUnchanged'] and result['dependenciesUnchanged'] and result['noJvmDiagnostics']
    assert not result['resourceGuard']['aborted']
    assert result['admission']['otherJavaProcesses'] == 0
    assert min(result['admission']['physicalMiB'], result['admission']['commitMiB']) >= 1000
    assert result['admission']['diskMiB'] >= 1024
    assert result['resourceGuard']['minimumAvailableMiB'] == 384
    assert min(result['resourceGuard']['minimumPhysicalMiB'], result['resourceGuard']['minimumCommitMiB']) >= 384
    assert result['resourceGuard']['minimumFreeDiskMiB'] >= 128
    ss = suites(folder / 'reports.zip')
    totals = {k: sum(int(s.get(k, '0')) for s in ss) for k in ('tests', 'failures', 'errors', 'skipped')}
    assert totals == result['tests'] == dict(tests=138, failures=0, errors=0, skipped=0)
    assert len(ss) == result['reports'] == 4 and {s.get('name') for s in ss} == selected
    for suite in ss:
        properties = {p.get('name'): p.get('value') for p in suite.find('properties')}
        assert properties['java.specification.version'] == jdk
    for archive_name, record_name in (('source.zip', 'source-hashes.json'), ('compiled.zip', 'compiled-hashes.json')):
        expected = read(folder / record_name)
        with zipfile.ZipFile(folder / archive_name) as z:
            assert len(z.namelist()) == len(expected) and {n: sha(z.read(n)) for n in z.namelist()} == expected
    assert read(folder / 'source-hashes.json') == inputs
    compiled = read(folder / 'compiled-hashes.json')
    assert len(compiled) == summary['compiledFilesPerJdk'][jdk]
    with zipfile.ZipFile(folder / 'compiled.zip') as z:
        modules = set()
        for name in z.namelist():
            if '/target/classes/' in name and name.endswith('.class'):
                modules.add(name.split('/')[0])
                data = z.read(name)
                assert data[:4] == bytes.fromhex('cafebabe') and int.from_bytes(data[6:8], 'big') == 65
        assert modules == {'stargenesis-' + m for m in ('api', 'design', 'sim', 'integrations', 'paper', 'helstera', 'craftengine', 'cookery')}
    for name, digest in read(folder / 'test-dependencies.json').items(): assert sha(Path(name).read_bytes()) == digest
    dependencies = read(folder / 'provider-dependencies.json')
    for name, digest in dependencies['artifacts'].items(): assert sha(Path(name).read_bytes()) == digest
    for category in ('locks', 'historicalPreparationEvidence'):
        for name, digest in dependencies[category].items(): assert sha((root / name).read_bytes()) == digest
    current = cases(ss)
    assert previous <= current and sum((current - previous).values()) == 99 and all(n == 1 for n in current.values())
    all_cases[jdk] = current
assert all_cases['21'] == all_cases['25']
assert summary['originalReports'] == 8 and summary['newTests'] == 99
assert summary['relatedTestsPerJdk'] == 138 and summary['relatedClassesPerJdk'] == 4
assert summary['scenariosPerJdk'] == len(measurements) == 99
assert summary['checkpointsPerJdk'] == sum(r['checkpoints'] for r in measurements)
assert summary['maximumEvidenceBytes'] == max(r['maximumBytes'] for r in measurements)
assert summary['maximumEvidenceCase'] == max(measurements,key=lambda r:r['maximumBytes'])
assert summary['terminalReasons'] == dict(Counter(r['reason'] for r in measurements))
print(json.dumps(dict(passed=True, files=len(manifest), sourceInputs=401, relatedTestsPerJdk=138, classes=4, newTests=99)))
