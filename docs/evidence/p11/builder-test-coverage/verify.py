from collections import Counter
from pathlib import Path
import hashlib, json, subprocess, sys, tempfile, types, xml.etree.ElementTree as ET, zipfile

sys.dont_write_bytecode = True
root = next(path for path in Path(__file__).resolve().parents if (path / 'scripts/build_release_candidate.py').is_file())
out = root / 'docs/evidence/p11/builder-test-coverage'
sha = lambda data: hashlib.sha256(data).hexdigest()
read = lambda path: json.loads(path.read_text(encoding='utf-8-sig'))
normalize = lambda data: data.replace(b'\r\n', b'\n')
manifest = read(out / 'manifest.json')
assert {path.relative_to(out).as_posix() for path in out.rglob('*') if path.is_file()} == set(manifest) | {'manifest.json'}
for name, record in manifest.items():
    data = (out / name).read_bytes()
    assert dict(bytes=len(data), sha256=sha(data)) == record, name
    if '--staged' in sys.argv:
        assert subprocess.check_output(['git', 'show', ':' + (out / name).relative_to(root).as_posix()], cwd=root) == data, name
if '--staged' in sys.argv:
    assert subprocess.check_output(['git', 'show', ':' + (out / 'manifest.json').relative_to(root).as_posix()], cwd=root) == (out / 'manifest.json').read_bytes()
summary = read(out / 'summary.json')
source_hashes = read(out / 'source-hashes.json')
with zipfile.ZipFile(out / 'current-source.zip') as archive:
    assert set(archive.namelist()) == set(source_hashes)
    for name, digest in source_hashes.items():
        data = archive.read(name)
        assert sha(data) == digest == sha((root / name).read_bytes()), name
        if '--staged' in sys.argv:
            assert normalize(subprocess.check_output(['git', 'show', ':' + name], cwd=root)) == normalize(data), name
    builder = types.ModuleType('archived_builder')
    builder.__file__ = str(root / 'scripts/build_release_candidate.py')
    exec(compile(archive.read('scripts/build_release_candidate.py'), builder.__file__, 'exec'), builder.__dict__)
assert summary['changedSources'] == {name: source_hashes[name] for name in summary['changedSources']}
with zipfile.ZipFile(out / 'base-source.zip') as archive:
    for name in archive.namelist():
        assert archive.read(name) == subprocess.check_output(['git', 'show', summary['baseCommit'] + ':' + name], cwd=root)
    with zipfile.ZipFile(out / 'negative-final-source.zip') as old:
        assert normalize(old.read('build_release_candidate.py')) == normalize(archive.read('scripts/build_release_candidate.py'))
final, negative = read(out / 'final.json'), read(out / 'negative-recorded.json')
assert final['passed'] and final['tests'] == len(set(final['cases'])) == 102
assert not final['failures'] and not final['errors'] and not final['skipped']
assert negative['tests'] == len(set(negative['cases'])) == 12 and set(negative['cases']) <= set(final['cases'])
assert not negative['passed'] and len(negative['failures']) == 25 and len(negative['errors']) == 1 and not negative['skipped']
assert 'Ran 102 tests' in (out / 'final.log').read_text(encoding='utf-8')
assert 'FAILED (failures=25, errors=1)' in (out / 'negative-recorded.log').read_text(encoding='utf-8')
prior = root / 'docs/evidence/p11/unit-refresh-20261129'
previous_inputs = read(prior / 'runtime-21.json')['sourceInputs']
changes = {name: dict(before=digest, after=sha((root / name).read_bytes()))
           for name, digest in previous_inputs.items() if sha((root / name).read_bytes()) != digest}
assert len(previous_inputs) == 405 and changes == summary['priorBuildInputChanges']
assert set(changes) == {'scripts/build_release_candidate.py'}
inventory = read(prior / 'inventory.json')['testSourceInventory']
validation = read(out / 'real-report-validation.json')
assert validation['passed'] and len(inventory) == 134
for jdk, record in validation['java'].items():
    assert jdk in ('21', '25') and record['withheldRealClassRejected']
    with tempfile.TemporaryDirectory(prefix='stargenesis-report-verification-') as temporary:
        destination = Path(temporary)
        reports, cases = {}, Counter()
        for name, digest in record['sourceArchives'].items():
            path = root / name
            assert sha(path.read_bytes()) == digest, name
            with zipfile.ZipFile(path) as archive:
                assert len(archive.namelist()) == len(set(archive.namelist()))
                if path.name == 'source.zip':
                    for source in inventory.values():
                        data = archive.read(source)
                        assert sha(data) == previous_inputs[source] == sha((root / source).read_bytes()), source
                        target = destination / source
                        target.parent.mkdir(parents=True, exist_ok=True)
                        target.write_bytes(data)
                else:
                    assert path.name == 'reports.zip'
                    for report in archive.namelist():
                        data = archive.read(report)
                        suite = ET.fromstring(data)
                        identity = suite.get('name')
                        module = inventory[identity].split('/')[0]
                        relative = module + '/target/surefire-reports/TEST-' + identity + '.xml'
                        assert relative not in reports
                        reports[relative] = sha(data)
                        target = destination / relative
                        target.parent.mkdir(parents=True, exist_ok=True)
                        target.write_bytes(data)
                        cases.update((case.get('classname'), case.get('name')) for case in suite.findall('testcase'))
        assert reports == record['copiedReports'] and len(reports) == 134
        assert sorted(cases.elements()) == [tuple(case) for case in record['cases']] and max(cases.values()) == 1
        assert builder.test_totals(destination, builder.selected_modules(tuple(builder.PROFILES))) == record['allProfiles'] == dict(reports=134, tests=1568, failures=0, errors=0, skipped=0)
        assert builder.test_totals(destination, builder.MODULES) == record['defaultSubset'] == dict(reports=129, tests=1451, failures=0, errors=0, skipped=0)
        target = destination / next(name for name in reports if 'FactoryServiceTest' in name)
        withheld = target.with_suffix('.withheld')
        target.rename(withheld)
        try:
            builder.test_totals(destination, builder.selected_modules(tuple(builder.PROFILES)))
        except RuntimeError as failure:
            assert 'unexecuted test classes' in str(failure)
        else:
            raise AssertionError('Missing real class report was accepted')
        withheld.rename(target)
assert validation['java']['21']['cases'] == validation['java']['25']['cases']
print(json.dumps(dict(passed=True, pythonTests=102, newCases=12, archivedJavaTestsPerJdk=1568,
                     archivedClassesPerJdk=134, newJavaRuns=0, staged='--staged' in sys.argv)))
