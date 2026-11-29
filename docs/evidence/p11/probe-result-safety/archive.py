from datetime import datetime, timezone
from pathlib import Path
import hashlib, json, shutil, subprocess, zipfile

ROOT = Path(__file__).resolve().parents[2]; WORK = Path(__file__).resolve().parent
OUT = ROOT / 'docs/evidence/p11/probe-result-safety'; OUT.mkdir()
sha = lambda data: hashlib.sha256(data).hexdigest()
read = lambda path: json.loads(path.read_text(encoding='utf-8'))
save = lambda path, value: path.write_text(json.dumps(value, indent=2) + '\n', encoding='utf-8')
base = read(WORK / 'base.json')
assert subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=ROOT, text=True).strip() == base['commit']
changed = ['scripts/probe_results.py', 'scripts/test_signer_probe_results.py', 'scripts/test_release_artifact_signer.py',
           'scripts/test_signed_design_package_signer.py', '.github/workflows/verify.yml']
paths = subprocess.check_output(['git', 'ls-files', 'scripts'], cwd=ROOT, text=True).splitlines()
paths += changed + ['.work/rc6-build/' + name for name in ('safety.py', 'run_probes.py', 'optional_manifest_probe.py', 'run_candidate.py', 'test-expectation.json')]
paths += ['.work/probe-safety/' + name for name in ('test_probe_runner.py', 'validate.py', 'real_signer_child.py', 'run_real_signers.py')]
paths += ['.work/rc6-runner-hardening/test_safety.py']
hashes = {}
with zipfile.ZipFile(OUT / 'current-source.zip', 'x', zipfile.ZIP_DEFLATED) as archive:
    for name in sorted(set(paths)):
        data = (ROOT / name).read_bytes(); hashes[name] = sha(data); archive.writestr(name, data)
with zipfile.ZipFile(OUT / 'before-source.zip', 'x', zipfile.ZIP_DEFLATED) as archive:
    for name, digest in base['sourceHashes'].items():
        data = (WORK / 'before' / name).read_bytes(); assert sha(data) == digest; archive.writestr(name, data)
for name in ('base.json', 'signer-focused.log', 'negative.json', 'python-final.json', 'python-final.log',
             'local-final.json', 'local-final.log', 'runner-first.log', 'runner-first-source.zip', 'runner-second.log',
             'real-signers.json', 'build-admission.jsonl', 'archive.py'):
    shutil.copyfile(WORK / name, OUT / name)
for version in ('21', '25'):
    destination = OUT / ('java-' + version); destination.mkdir()
    for name in ('runtime.json', 'attempt.json', 'result.json', 'launch.log'):
        shutil.copyfile(WORK / ('java-' + version) / name, destination / name)
shutil.copyfile(WORK / 'verify_archive.py', OUT / 'verify.py')
(OUT / '.gitattributes').write_text('* -text -whitespace\n', encoding='utf-8')
save(OUT / 'source-hashes.json', hashes)
previous = read(ROOT / 'docs/evidence/p11/builder-test-coverage/final.json')
final = read(OUT / 'python-final.json'); local = read(OUT / 'local-final.json')
assert final['passed'] and final['tests'] == 112 and set(previous['cases']) < set(final['cases'])
assert len(set(final['cases']) - set(previous['cases'])) == 10
assert local['passed'] and local['tests'] == 32
guard_minima = {key: min(read(OUT / ('java-' + version) / 'attempt.json')['resourceGuard'][key] for version in ('21', '25'))
                for key in ('minimumPhysicalMiB', 'minimumCommitMiB', 'minimumFreeDiskMiB')}
save(OUT / 'summary.json', dict(recordedAt=datetime.now(timezone.utc).isoformat(), baseCommit=base['commit'],
    change='Require exact expected signer CLI rejection; guard all deferred RC6 probe process trees and preserve incomplete outcomes.',
    changedSources={name: hashes[name] for name in changed}, newPythonTests=10, fullPythonTests=112, previousPythonTestsPreserved=102,
    newLocalTests=14, allLocalTests=32, previousLocalTestsPreserved=18, localTestsInCi=False,
    failures=0, errors=0, skipped=0, reproducedOldFalsePositives=16,
    initialLocalFailure=dict(tests=14, errors=17, reason='Windows 8.3 temporary root compared with expanded absolute file paths; normalize root and work at both entry points. First source and failure log preserved.'),
    actualJdkChecks=dict(jdk=['21', '25'], casesPerJdk=['Release valid signature and exact SBOM mismatch rejection',
        'Design valid signature and exact unknown-key rejection', 'Alternate valid signature rejected as publisher signature mismatch'],
        privateTestKeysRemoved=True, guarded=True, resourceGuardMinimaMiB=guard_minima,
        source='Current Java unchanged: reused and rehashed754compiledfiles/73dependencies perJDK; fresh standalone design signer CLI compilation.'),
    limits=['Formal Python suite uses mocked failures; local runner suite additionally executes twelve real lightweight Python children plus the existing single-child test.',
        'Real signer unit fixtures hash a small non-plugin artifact and use current compiled API/design classes. No new shaded plugin or complete1568Java test matrix run.',
        'All405 candidate build inputs unchanged from current pre-batch expectation; probe scripts are captured separately and checked by the local runner.',
        'Expected rejection requires exit1 and exact stderr line. This is an internal CLI output contract, not authentication of a hostile executable or forged logs.',
        'Windows parent polls resources and owns temporary directories; this is not reservation or an absolute OOM/OS-cleanup guarantee.',
        'Local orchestration helpers live under .work; restore current-source.zip paths to reproduce their32tests. They are not formal CI inputs.',
        'No candidate, server, real provider, official signing, acceptance or push.'], acceptance='deferred', push=False))
save(OUT / 'manifest.json', {path.relative_to(OUT).as_posix(): dict(bytes=path.stat().st_size, sha256=sha(path.read_bytes()))
                           for path in sorted(OUT.rglob('*')) if path.is_file()})
print(json.dumps(dict(evidence=OUT.relative_to(ROOT).as_posix(), pythonTests=112, localTests=32, sources=len(hashes))))
