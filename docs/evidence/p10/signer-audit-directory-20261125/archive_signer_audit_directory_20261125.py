from pathlib import Path
import datetime, hashlib, json, os, platform, shutil, subprocess
import cryptography

root = Path('/home/add/stargenesis')
work = root / '.work/signer-audit-directory-20261125'
out = root / 'docs/evidence/p10/signer-audit-directory-20261125'
assert not out.exists() and not out.with_suffix('.json').exists()
sha = lambda path: hashlib.sha256(Path(path).read_bytes()).hexdigest()
verification = json.loads((work / 'verification.json').read_text())
assert verification['lifecycle'] == 'completed' and verification['passed']
pids = [verification['worker_pid']] + [r['worker_pid'] for r in verification['runs']]
for log in ['targeted.log', 'java21-signing.log', 'java25-signing.log']:
    for line in (work / log).read_text().splitlines():
        if line.startswith('# {'):
            value = json.loads(line[2:])
            for key in ['processPid', 'recoveryProcessPid']:
                if key in value:
                    pids.append(value[key])
pids = sorted(set(pids))
assert all(not Path('/proc', str(pid)).exists() for pid in pids)
for pattern in ['sg-organization-signing-*', 'sg-signer-directory-probe-*', 'sgdesign-interop-*']:
    assert not list(Path('/tmp').glob(pattern)), pattern
head = subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=root, text=True).strip()
proofs = json.loads((work / 'independent-probes.json').read_text())
summary = {
    'phase': 'P10 retain audit directory identity and verify running signer lock ownership',
    'created_at': datetime.datetime.now(datetime.timezone.utc).isoformat(),
    'base_commit': 'd301dbb', 'implementation_commit': head,
    'new_tests': 17, 'strengthened_existing_tests': 1, 'targeted_tests': 18,
    'signer_tests_per_jdk': 51, 'signing_and_interop_per_jdk': 61,
    'source_sha256': verification['source_sha256'], 'observed_owned_processes_exited': pids,
    'temporary_credentials_and_probe_directories_removed': True,
    'environment': {'node': subprocess.check_output(['node', '--version'], text=True).strip(),
                    'python': platform.python_version(), 'cryptography': cryptography.__version__,
                    'platform': platform.system(), 'uid': os.getuid()},
    'java_build_reused': json.loads((work / 'java-build-reuse.json').read_text()),
    'independent_probe_receipts': proofs['receipts_verified'],
    'independent_signed_artifacts': proofs['distinct_signed_artifacts'],
    'scope': [
        'Baseline production ledger probes show a directory symlink accepts a receipt read and writes a new '
        'receipt through the link before directory synchronization fails; an empty replacement directory '
        'accepts a sequence-2 commit without its predecessor on disk; and permissions relaxed to 0755 still '
        'permit replay and new commit. After measurement, the baseline replacement receipt is copied back '
        'beside its original predecessor so both already known receipts can be recovered. All fixtures are temporary.',
        'A process now pins the audit directory device/inode using bigint stat values. Access, reload, direct '
        'receipt reads, commit and synchronization check type/identity/private POSIX permissions. Rejected '
        'directory checks preserve index/head and mark the ledger unavailable until the original directory '
        'returns. Live path disappearance does not create a fresh directory or reset deduplication.',
        'The signing service verifies its exact owned lock bytes before replay/new validation and again after '
        'asynchronous Java verification before commit; lock creation/release check the same pinned directory. '
        'The original stale lock is never automatically removed. Parent directories and the service account '
        'remain trusted; pathname checks are not a general guarantee against hostile simultaneous filesystem races.',
        'Seventeen added mTLS regressions cover eight directory faults, six lock faults, directory/lock changes '
        'while a wrapper deliberately holds a real Java validation subprocess, and shutdown through a directory '
        'link. An existing FIFO-lock test also verifies signing refusal and responsive key queries. Originals '
        'stay intact, retries return the exact prior response, repaired new operations use sequence 2, and '
        'shutdown preserves foreign paths/owned data for explicit recovery after observing process exit.',
        'Two new test bodies executed against d301dbb production modules fail as expected: copied replacement '
        'directory and changed lock token still return signed 200 replay responses. The baseline log and current '
        'test source used with those old modules are retained and are not counted as passing tests. All eighteen '
        'targeted checks pass with the fix.',
        'Java 21/25 each pass 51 signer plus 10 interoperability tests, including earlier rollback anchors, FIFO '
        'refusal, 512 large records under 64 MiB old-space and 4096-record restart/retry/offline verification. '
        'Full-capacity HTTP tests use one real signing request, 4095 production commit calls and three mTLS '
        'retries, not 4096 HTTP signing requests. Fifty unchanged independent Node checks are reused after '
        'source/log hash verification.',
        'Independent Python verifies all nine raw probe receipts, six distinct Ed25519 artifacts, design '
        'content hashes and original/appended chains; the portable auditor additionally checks source hashes '
        'and mTLS diagnostics. All 307 tracked Java module files and both exact JAR hashes are unchanged, '
        'supporting reuse of the earlier 740-test builds. No Maven/Minecraft, real organization identity/custody, '
        'human, physical power-loss or P11 performance acceptance is claimed. Real settlement stays disabled.'
    ]
}
copies = []
def copy(source, target):
    source = Path(source)
    assert source.is_file() and not source.is_symlink(), source
    copies.append((source, out / target, sha(source)))

for name in ['probe.mjs', 'before.json', 'before.stderr', 'after.json', 'after.stderr',
             'baseline-mtls.json', 'baseline-mtls.log', 'targeted.log', 'source-freeze.json', 'verification.json',
             'runner.log', 'java21-signing.log', 'java25-signing.log', 'independent-probes.json',
             'java-build-reuse.json', 'node-reuse.json', 'boundaries.log', 'finalization-attempt01.json']:
    copy(work / name, name)
for directory in ['before', 'after', 'before-source']:
    for path in sorted((work / directory).iterdir()):
        if directory == 'before-source':
            if path.name.endswith('.test.mjs'):
                assert path.read_bytes() == (root / 'scripts' / path.name).read_bytes()
            else:
                assert subprocess.check_output(['git', 'show', 'd301dbb:scripts/' + path.name], cwd=root) == path.read_bytes()
        copy(path, directory + '/' + path.name)
for source, digest in verification['source_sha256'].items():
    assert sha(root / source) == digest
    assert subprocess.check_output(['git', 'show', head + ':' + source], cwd=root) == (root / source).read_bytes()
    copy(root / source, 'source/' + source)
for name, target in [
    ('verify_signer_audit_directory_20261125.py', 'verify_signer_audit_directory_20261125.py'),
    ('archive_signer_audit_directory_20261125.py', 'archive_signer_audit_directory_20261125.py'),
    ('audit_signer_audit_directory_20261125.py', 'portable-auditor.py')]:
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
