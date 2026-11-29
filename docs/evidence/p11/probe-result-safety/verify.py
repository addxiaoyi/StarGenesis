from pathlib import Path
import hashlib, json, subprocess, sys, zipfile

ROOT = next(path for path in Path(__file__).resolve().parents if (path / 'scripts/build_release_candidate.py').is_file())
OUT = ROOT / 'docs/evidence/p11/probe-result-safety'
read = lambda path: json.loads(path.read_text(encoding='utf-8'))
sha = lambda data: hashlib.sha256(data).hexdigest()
normalize = lambda data: data.replace(b'\r\n', b'\n')
manifest = read(OUT / 'manifest.json')
assert {path.relative_to(OUT).as_posix() for path in OUT.rglob('*') if path.is_file()} == set(manifest) | {'manifest.json'}
for name, record in manifest.items():
    data = (OUT / name).read_bytes()
    assert dict(bytes=len(data), sha256=sha(data)) == record, name
    if '--staged' in sys.argv:
        assert subprocess.check_output(['git', 'show', ':' + (OUT / name).relative_to(ROOT).as_posix()], cwd=ROOT) == data
if '--staged' in sys.argv:
    assert subprocess.check_output(['git', 'show', ':' + (OUT / 'manifest.json').relative_to(ROOT).as_posix()], cwd=ROOT) == (OUT / 'manifest.json').read_bytes()
hashes = read(OUT / 'source-hashes.json'); base = read(OUT / 'base.json'); summary = read(OUT / 'summary.json')
with zipfile.ZipFile(OUT / 'current-source.zip') as archive:
    assert {name: sha(archive.read(name)) for name in archive.namelist()} == hashes
    for name, digest in hashes.items():
        data = (ROOT / name).read_bytes(); assert sha(data) == digest, name
        if name.endswith('.py'): compile(data, name, 'exec')
        if '--staged' in sys.argv and not name.startswith('.work/'):
            assert normalize(subprocess.check_output(['git', 'show', ':' + name], cwd=ROOT)) == normalize(data), name
with zipfile.ZipFile(OUT / 'before-source.zip') as archive:
    assert {name: sha(archive.read(name)) for name in archive.namelist()} == base['sourceHashes']
    for name in base['sourceHashes']:
        if not name.startswith('.work/'):
            assert normalize(subprocess.check_output(['git', 'show', base['commit'] + ':' + name], cwd=ROOT)) == normalize(archive.read(name))
assert summary['changedSources'] == {name: hashes[name] for name in summary['changedSources']}
negative = read(OUT / 'negative.json')
assert negative['passed'] and negative['falsePositiveCases'] == len(negative['cases']) == 16
assert all(case['oldAccepted'] and case['currentRejected'] for case in negative['cases'])
python, local = read(OUT / 'python-final.json'), read(OUT / 'local-final.json')
for result, count in ((python, 112), (local, 32)):
    assert result['passed'] and result['tests'] == len(set(result['cases'])) == count
    assert not result['failures'] and not result['errors'] and not result['skipped']
previous = read(ROOT / 'docs/evidence/p11/builder-test-coverage/final.json')
assert len(set(python['cases']) - set(previous['cases'])) == 10 and set(previous['cases']) < set(python['cases'])
previous_local = read(ROOT / 'docs/evidence/p11/rc6-runner-hardening/final.json')
assert len(set(local['cases']) - set(previous_local['cases'])) == 14 and set(previous_local['cases']) < set(local['cases'])
assert 'Ran 14 tests' in (OUT / 'runner-first.log').read_text(encoding='utf-8')
assert 'FAILED (errors=17)' in (OUT / 'runner-first.log').read_text(encoding='utf-8')
assert read(OUT / 'real-signers.json')['passed']
expectation = read(ROOT / '.work/rc6-build/test-expectation.json')
for jdk in ('21', '25'):
    out = OUT / ('java-' + jdk); result = read(out / 'result.json'); attempt = read(out / 'attempt.json'); runtime = read(out / 'runtime.json')
    assert result['passed'] and len(result['checks']) == 3 and result['privateTestKeysRemoved']
    assert result['release']['passed'] and result['release']['privateTestKeyRemoved']
    for reason in ('Signed design operation failed: Publisher key is not trusted', 'Signed design operation failed: Publisher signature mismatch'):
        assert any(reason in diagnostic.splitlines() for diagnostic in result['designDiagnostics'])
    assert attempt['passed'] and attempt['exitCode'] == 0 and not attempt['resourceGuard']['aborted']
    assert attempt['sourceUnchanged'] and attempt['parentTemporaryDirectoryRemoved']
    assert attempt['sourceHashes'] == {name: hashes[name] for name in attempt['sourceHashes']}
    assert attempt['buildInputHashes'] == expectation['sourceHashes'] and len(attempt['buildInputHashes']) == 405
    for name, digest in attempt['buildInputHashes'].items(): assert sha((ROOT / name).read_bytes()) == digest
    assert sha((out / 'runtime.json').read_bytes()) == attempt['runtimeSha256']
    assert len(runtime['compiledOutputs']) == attempt['compiledFiles'] == 754
    assert len(runtime['dependencySha256']) == attempt['dependencyJars'] == 73
    assert {name for name, digest in runtime['sourceInputs'].items() if attempt['buildInputHashes'].get(name) != digest} == {'scripts/build_release_candidate.py'}
    old = read(ROOT / f'docs/evidence/p11/unit-refresh-20261129/runtime-{jdk}.json')
    assert runtime == old
    for name, digest in runtime['compiledOutputs'].items(): assert sha((Path(runtime['source']) / name).read_bytes()) == digest
    for name, digest in runtime['dependencySha256'].items():
        digest_now = hashlib.sha256()
        with Path(name).open('rb') as stream:
            for chunk in iter(lambda: stream.read(1048576), b''): digest_now.update(chunk)
        assert digest_now.hexdigest() == digest
    guard = attempt['resourceGuard']
    assert min(guard['minimumPhysicalMiB'], guard['minimumCommitMiB']) >= 384 and guard['minimumFreeDiskMiB'] >= 256
print(json.dumps(dict(passed=True, pythonTests=112, localTests=32, oldFalsePositives=16,
                     realSignerJdks=[21, 25], candidateStarted=False, staged='--staged' in sys.argv)))
