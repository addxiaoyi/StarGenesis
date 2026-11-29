from pathlib import Path
from collections import Counter
import hashlib, json, subprocess, sys, xml.etree.ElementTree as ET, zipfile
sys.dont_write_bytecode = True
root = next(p for p in Path(__file__).resolve().parents if (p / 'scripts/build_release_candidate.py').is_file())
out = root / 'docs/evidence/p6/storage-admission'
read = lambda p: json.loads(p.read_text(encoding='utf-8-sig'))
sha = lambda b: hashlib.sha256(b).hexdigest()
summary = read(out / 'summary.json')
manifest = read(out / 'manifest.json')
base = summary['baseCommit']
assert {p.relative_to(out).as_posix() for p in out.rglob('*') if p.is_file()} == set(manifest) | {'manifest.json'}
for name, record in manifest.items():
    data = (out / name).read_bytes()
    assert len(data) == record['bytes'] and sha(data) == record['sha256']
    if '--staged' in sys.argv:
        assert subprocess.check_output(['git', 'show', ':' + (out / name).relative_to(root).as_posix()], cwd=root) == data
if '--staged' in sys.argv:
    assert subprocess.check_output(['git', 'show', ':' + (out / 'manifest.json').relative_to(root).as_posix()], cwd=root) == (out / 'manifest.json').read_bytes()
inputs = read(out / 'final-21/source-hashes.json')
assert inputs == read(out / 'final-25/source-hashes.json') and len(inputs) == 405
assert len(summary['sourceSha256']) == 4 and all(inputs[n] == h for n, h in summary['sourceSha256'].items())
for name, digest in inputs.items():
    data = (root / name).read_bytes()
    assert sha(data) == digest
    if '--staged' in sys.argv:
        assert subprocess.check_output(['git', 'show', ':' + name], cwd=root).replace(b'\r\n', b'\n') == data.replace(b'\r\n', b'\n')
with zipfile.ZipFile(out / 'parent-changed-source.zip') as z:
    assert len(z.namelist()) == 2
    for name in z.namelist(): assert z.read(name) == subprocess.check_output(['git', 'show', base + ':' + name], cwd=root)

def suites(path):
    with zipfile.ZipFile(path) as z:
        assert len(z.namelist()) == len(set(z.namelist()))
        return [ET.fromstring(z.read(n)) for n in z.namelist()]

def cases(ss):
    return Counter((c.get('classname'), c.get('name')) for s in ss for c in s.findall('testcase'))

selected = set(read(out / 'selection.json')['classes'])
assert len(selected) == 8
baseline = read(out / 'baseline.json')
previous = Counter(tuple(c) for c in baseline['cases'])
reconstructed = Counter()
for name, digest in baseline['priorReportArchives'].items():
    archive = root / name
    assert sha(archive.read_bytes()) == digest
    reconstructed.update(cases(s for s in suites(archive) if s.get('name') in selected))
assert reconstructed == previous and sum(previous.values()) == 56
measurements = read(out / 'measurements.json')
all_cases = {}
reports = 0
expected = {'negative-21': (2, 1, 0), 'focused-21': (12, 0, 1), 'final-21': (68, 0, 0), 'final-25': (68, 0, 0)}
for label in expected:
    folder = out / label
    result = read(folder / 'result.json')
    assert result['sourceUnchanged'] and result['dependenciesUnchanged'] and result['noJvmDiagnostics']
    assert not result['resourceGuard']['aborted'] and result['admission']['otherJavaProcesses'] == 0
    assert min(result['admission']['physicalMiB'], result['admission']['commitMiB']) >= 1000 and result['admission']['diskMiB'] >= 1024
    assert result['resourceGuard']['minimumAvailableMiB'] == 384
    assert min(result['resourceGuard']['minimumPhysicalMiB'], result['resourceGuard']['minimumCommitMiB']) >= 384
    assert result['resourceGuard']['minimumFreeDiskMiB'] >= 128
    ss = suites(folder / 'reports.zip')
    totals = {k: sum(int(s.get(k, '0')) for s in ss) for k in ('tests', 'failures', 'errors', 'skipped')}
    n, f, e = expected[label]
    assert totals == result['tests'] == dict(tests=n, failures=f, errors=e, skipped=0)
    assert result['passed'] == label.startswith('final') and result['exitCode'] == (0 if label.startswith('final') else 1)
    assert len(ss) == result['reports']
    reports += len(ss)
    for suite in ss:
        properties = {p.get('name'): p.get('value') for p in suite.find('properties')}
        assert properties['java.specification.version'] == label.rsplit('-', 1)[1]
    for archive_name, record_name in (('source.zip', 'source-hashes.json'), ('compiled.zip', 'compiled-hashes.json')):
        with zipfile.ZipFile(folder / archive_name) as z:
            expected_hashes = read(folder / record_name)
            assert len(z.namelist()) == len(expected_hashes) and {n: sha(z.read(n)) for n in z.namelist()} == expected_hashes
    if label == 'negative-21':
        assert len(read(folder / 'source-hashes.json')) == 404
        failures = [(c.get('name'), c.find('failure')) for s in ss for c in s.findall('testcase') if c.find('failure') is not None]
        assert len(failures) == 1 and failures[0][0] == 'startRejectsCatalogWithoutFutureCapacityAndPreservesHistoricalSelection'
        with zipfile.ZipFile(folder / 'source.zip') as z:
            for name in z.namelist():
                if '/src/main/' in name or name.endswith('pom.xml'):
                    assert z.read(name).replace(b'\r\n', b'\n') == subprocess.check_output(['git', 'show', base + ':' + name], cwd=root).replace(b'\r\n', b'\n')
    elif label == 'focused-21':
        earlier = read(folder / 'source-hashes.json')
        assert set(earlier) == set(inputs)
        assert {name for name in inputs if inputs[name] != earlier[name]} == {
            'stargenesis-paper/src/test/java/dev/stargenesis/paper/factory/FactoryStorageAdmissionTest.java'}
        errors = [c.get('name') for s in ss for c in s.findall('testcase') if c.find('error') is not None]
        assert errors == ['activeReservationsSurviveRestartAndTerminalHistoryReleasesOnlyUnusedSpace(boolean)[2]']
    else:
        assert read(folder / 'source-hashes.json') == inputs and len(ss) == 8 and {s.get('name') for s in ss} == selected
        jdk = label.rsplit('-', 1)[1]
        assert sorted(line.decode('ascii') for line in (folder / 'maven.log').read_bytes().splitlines() if line.startswith(b'P6_STORAGE ')) == measurements[jdk]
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
    assert all(n == 1 for n in current.values())
    if label.startswith('final'): assert previous <= current and sum((current - previous).values()) == 12
    all_cases[label] = current
assert all_cases['final-21'] == all_cases['final-25']
assert all_cases['focused-21'] == all_cases['final-21'] - previous
assert reports == summary['originalReports'] == 18 and summary['newTests'] == 12
assert summary['relatedTestsPerJdk'] == 68 and summary['relatedClassesPerJdk'] == 8
assert measurements['21'] == measurements['25'] and len(measurements['21']) == 8
print(json.dumps(dict(passed=True, files=len(manifest), sourceInputs=405, relatedTestsPerJdk=68, classes=8, newTests=12)))
