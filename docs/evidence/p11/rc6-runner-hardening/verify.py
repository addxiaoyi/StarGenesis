from pathlib import Path
import hashlib, json, subprocess, sys, zipfile

root = next(path for path in Path(__file__).resolve().parents if (path / 'scripts/build_release_candidate.py').is_file())
out = root / 'docs/evidence/p11/rc6-runner-hardening'
read = lambda path: json.loads(path.read_text(encoding='utf-8-sig'))
sha = lambda data: hashlib.sha256(data).hexdigest()
manifest = read(out / 'manifest.json')
assert {path.relative_to(out).as_posix() for path in out.rglob('*') if path.is_file()} == set(manifest) | {'manifest.json'}
for name, record in manifest.items():
    data = (out / name).read_bytes()
    assert dict(bytes=len(data), sha256=sha(data)) == record, name
    if '--staged' in sys.argv:
        assert subprocess.check_output(['git', 'show', ':' + (out / name).relative_to(root).as_posix()], cwd=root) == data
if '--staged' in sys.argv:
    assert subprocess.check_output(['git', 'show', ':' + (out / 'manifest.json').relative_to(root).as_posix()], cwd=root) == (out / 'manifest.json').read_bytes()
base = read(out / 'base.json')
with zipfile.ZipFile(out / 'before.zip') as archive:
    assert {name: sha(archive.read(name)) for name in archive.namelist()} == base['sourceHashes']
    for name in ('.work/rc6-build/run_candidate.py', '.work/rc6-build/verify_candidate.py'):
        assert "'tests': 1330" in archive.read(name).decode() and "'reports': 128" in archive.read(name).decode()
with zipfile.ZipFile(out / 'after.zip') as archive:
    hashes = read(out / 'source-hashes.json')
    assert {name: sha(archive.read(name)) for name in archive.namelist()} == hashes
    for name, digest in hashes.items():
        assert sha((root / name).read_bytes()) == digest, name
        if name.endswith('.py'): compile(archive.read(name), name, 'exec')
    expectation = json.loads(archive.read('.work/rc6-build/test-expectation.json'))
    assert len(expectation['sourceHashes']) == 405
    for name, digest in expectation['sourceHashes'].items():
        data = (root / name).read_bytes()
        assert sha(data) == digest, name
        if '--staged' in sys.argv:
            assert subprocess.check_output(['git', 'show', ':' + name], cwd=root).replace(b'\r\n', b'\n') == data.replace(b'\r\n', b'\n')
    assert sha((root / expectation['evidence']).read_bytes()) == expectation['evidenceSha256']
result = read(out / 'final.json')
assert result['tests'] == len(set(result['cases'])) == 18 and result['passed']
assert not result['failures'] and not result['errors'] and not result['skipped']
assert 'Ran 18 tests' in (out / 'final.log').read_text(encoding='utf-8')
real = read(out / 'real-validation.json')
assert real['sourceInputs'] == 405 and real['testExpectation'] == dict(tests=1568, reports=134, failures=0, errors=0, skipped=0)
assert set(real['archivedReportChecks']) == {'21', '25'}
for record in real['archivedReportChecks'].values():
    assert record['passed'] and record['tests'] == real['testExpectation']
print(json.dumps(dict(passed=True, localUnitTests=18, expectedTests=1568, expectedClasses=134,
                     candidateStarted=False, staged='--staged' in sys.argv)))
