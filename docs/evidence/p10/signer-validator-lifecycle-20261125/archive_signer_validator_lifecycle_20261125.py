from pathlib import Path
import datetime, hashlib, json, os, platform, re, shutil, subprocess

root = Path('/home/add/stargenesis')
work = root / '.work/signer-validator-lifecycle-20261125'
out = root / 'docs/evidence/p10/signer-validator-lifecycle-20261125'
assert not out.exists() and not out.with_suffix('.json').exists()
sha = lambda path: hashlib.sha256(Path(path).read_bytes()).hexdigest()
verification = json.loads((work / 'verification.json').read_text())
assert verification['lifecycle'] == 'completed' and verification['passed']
pids = [verification['worker_pid']] + [r['worker_pid'] for r in verification['runs']]
for log in ['before-probe.log', 'after-probe.log', 'baseline-regressions.log', 'targeted.log', 'java21-signing.log', 'java25-signing.log']:
    pids.extend(int(pid) for pid in re.findall(r'"(?:pid|processPid|recoveryProcessPid)":\s*(\d+)', (work / log).read_text()))
pids = sorted(set(pids))
assert all(not Path('/proc', str(pid)).exists() for pid in pids)
for pattern in ['sg-organization-signing-*', 'sgdesign-interop-*']:
    assert not list(Path('/tmp').glob(pattern)), pattern
head = subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=root, text=True).strip()
summary = {
    'phase': 'P10 retain signing queue ownership until failed validators close',
    'created_at': datetime.datetime.now(datetime.timezone.utc).isoformat(),
    'base_commit': '83556e5', 'implementation_commit': head,
    'new_tests': 9, 'targeted_tests': 9, 'signer_tests_per_jdk': 66, 'signing_and_interop_per_jdk': 76,
    'expected_baseline_failures': 4,
    'source_sha256': verification['source_sha256'], 'observed_owned_processes_exited': pids,
    'temporary_credentials_and_probe_directories_removed': True,
    'environment': {'node': subprocess.check_output(['node', '--version'], text=True).strip(),
                    'python': platform.python_version(), 'platform': platform.system(), 'uid': os.getuid()},
    'java_build_reused': json.loads((work / 'java-build-reuse.json').read_text()),
    'scope': ['An identical synthetic-mTLS probe runs against 83556e5 and the revised service. For stdout and stderr '
 'overflow, the old service starts the next validator before observing exit or close of the terminated '
 'child. The revised service observes both before starting queued validation. The probe forwards real spawn '
 'calls and records events without delaying or simulating exit. These are Node lifecycle observations, not '
 'OS scheduling measurements.',
 'The validator records the first error, clears its timeout and captured output, requests SIGKILL once and '
 'ignores further data. The request promise settles only on child close, retaining the signing queue slot '
 'and graceful-shutdown audit lock until the process and output streams close. The fixed 30-second timeout '
 'initiates termination; no OS reaping deadline or cleanup of arbitrary wrapper descendants is claimed. Java '
 'executables and wrappers remain trusted deployment components.',
 'Nine new tests cover stdout, stderr and combined output bounds, overflow after real Java canonicalization '
 'in the artifact-verification phase, an actual 30-second timeout, nonzero exit, signal exit, missing '
 'executable repair, and shutdown during a failed validator. Instrumentation forwards real spawn and kill '
 'calls. Failed request identities have no receipt; queued requests succeed only after close, the original '
 'request can then sign once, and restart replays its exact durable response. In the shutdown case the lock '
 'stays until child closure and no rejected receipt is committed.',
 'The four new output-bound regressions all fail as expected against the old module; their complete logs and '
 'exact test source are retained and excluded from pass totals. The targeted nine-test run uses that same '
 'test source. The final test source adds only a Windows skip to the executable-repair symlink test, which '
 'does not alter the Linux execution. Both JDK runs use the exact final source.',
 'Java 21 and 25 each pass 66 signer and 10 interoperability tests, including previous shutdown, '
 'directory/lock, FIFO, rollback-anchor, 512-record small-heap and 4096-record recovery cases. Fifty '
 'independent Node tests are reused after source and log hash checks. All 307 tracked Java module files and '
 'both exact JARs match the previous 740-test builds; target remains Java 21. Maven, Minecraft and frozen '
 'P11 were not rerun.',
 'The portable auditor checks all retained hashes, process event ordering, real-time timeout test duration, '
 'rejection/recovery assertions and expected baseline failures. It does not independently decode receipts or '
 'rerun requests. All recorded direct-child/wrapper, service and verification worker PIDs are absent after '
 'completion and temporary fixture credentials are removed. Local synthetic identities and process signals '
 'do not establish organization identity/custody, human, physical power-loss or Minecraft performance '
 'acceptance. Real settlement remains disabled.']
}
copies = []
def copy(source, target):
    source = Path(source)
    assert source.is_file() and not source.is_symlink(), source
    copies.append((source, out / target, sha(source)))

for name in ['validator-lifecycle-probe.test-fragment.mjs', 'baseline-regressions.log', 'before-probe.json', 'before-probe.log',
             'after-probe.json', 'after-probe.log', 'targeted.log', 'source-freeze.json', 'verification.json',
             'runner.log', 'java21-signing.log', 'java25-signing.log', 'java-build-reuse.json', 'node-reuse.json', 'boundaries.log']:
    copy(work / name, name)
for label in ['before', 'after']:
    for path in sorted((work / f'{label}-source').iterdir()):
        if path.name == 'regressions.test.mjs':
            assert sha(path) == json.loads((work / 'source-freeze.json').read_text())['targeted_source_sha256']
        elif path.name != 'probe.test.mjs':
            expected = subprocess.check_output(['git', 'show', '83556e5:scripts/' + path.name], cwd=root) if label == 'before' else (root / 'scripts' / path.name).read_bytes()
            assert path.read_bytes() == expected
        copy(path, f'{label}-source/' + path.name)
for source, digest in verification['source_sha256'].items():
    assert sha(root / source) == digest
    assert subprocess.check_output(['git', 'show', head + ':' + source], cwd=root) == (root / source).read_bytes()
    copy(root / source, 'source/' + source)
for name, target in [
    ('verify_signer_validator_lifecycle_20261125.py', 'verify_signer_validator_lifecycle_20261125.py'),
    ('archive_signer_validator_lifecycle_20261125.py', 'archive_signer_validator_lifecycle_20261125.py'),
    ('audit_signer_validator_lifecycle_20261125.py', 'portable-auditor.py')]:
    copy(root / '.work' / name, target)
reuse = json.loads((work / 'node-reuse.json').read_text())
copy(root / reuse['reused_log'], 'reused-node-tests.log')
for jdk in [21, 25]:
    copy(root / f'docs/evidence/p7/review-storage-paths-20261125/java{jdk}.json', f'reused-java{jdk}-build.json')
assert len({dest for _, dest, _ in copies}) == len(copies)
for source, dest, digest in copies:
    assert sha(source) == digest
    dest.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(source, dest)
summary['files'] = {str(path.relative_to(out)): sha(path) for path in sorted(out.rglob('*')) if path.is_file()}
(out / 'manifest.json').write_text(json.dumps(summary['files'], indent=2) + '\n')
out.with_suffix('.json').write_text(json.dumps(summary, indent=2) + '\n')
print(json.dumps({'summary': str(out.with_suffix('.json')), 'manifest_files': len(summary['files'])}))
