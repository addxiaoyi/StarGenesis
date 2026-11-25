from pathlib import Path
import datetime, hashlib, json, os, platform, shutil, subprocess

root = Path('/home/add/stargenesis')
work = root / '.work/signer-shutdown-20261125'
out = root / 'docs/evidence/p10/signer-shutdown-20261125'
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
for pattern in ['sg-organization-signing-*', 'sgdesign-interop-*']:
    assert not list(Path('/tmp').glob(pattern)), pattern
head = subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=root, text=True).strip()
summary = {
    'phase': 'P10 drain signing work and close incomplete transports during graceful shutdown',
    'created_at': datetime.datetime.now(datetime.timezone.utc).isoformat(),
    'base_commit': '577c928', 'implementation_commit': head,
    'new_tests': 6, 'targeted_tests': 6, 'signer_tests_per_jdk': 57, 'signing_and_interop_per_jdk': 67,
    'source_sha256': verification['source_sha256'], 'observed_owned_processes_exited': pids,
    'temporary_credentials_and_probe_directories_removed': True,
    'environment': {'node': subprocess.check_output(['node', '--version'], text=True).strip(),
                    'python': platform.python_version(), 'platform': platform.system(), 'uid': os.getuid()},
    'java_build_reused': json.loads((work / 'java-build-reuse.json').read_text()),
    'scope': [
        'An identical synthetic-mTLS probe runs against 577c928 and the revised service. Idle TLS, partial '
        'HTTP headers and a continuously trickled partial body all keep the old close() pending for the '
        'two-second observation window with its owned lock still present. The probe then closes only its '
        'own client to clean up. These are observed waits, not a claim of infinite hangs. The revised '
        'service finishes close() and removes its lock before client cleanup in all three cases.',
        'The service tracks raw TCP sockets and completion of admitted response streams. Shutdown marks '
        'the service closing, refuses newly completed bodies, drains the current signing operation, '
        'rejects queued operations, waits up to one second for admitted response streams after the queue '
        'settles, destroys remaining connections, then releases the owned lock. The response timer is '
        'cleared on completion. This is not a total shutdown deadline or a general disk/validator latency bound.',
        'Four direct-service regressions cover TCP before TLS, idle authenticated TLS, incomplete headers '
        'and incomplete bodies without client cooperation, including concurrent close calls and clean restart. '
        'One CLI child receives SIGTERM while all four connection types are open, exits 0 and removes its '
        'lock. One test deliberately holds a real Java validation subprocess, initiates shutdown with two '
        'queued operations and a partial-body connection, verifies the lock stays while work is running, '
        'then lets Java finish: the active request returns a durable signed 200, queued work returns '
        'SERVICE_STOPPING, and restart replays the exact original response.',
        'Java 21 and 25 each pass 57 signer plus 10 interoperability tests. Earlier directory/lock ownership, '
        'FIFO, rollback-anchor, 512-large-record old-space and full 4096-record retry/offline audit cases '
        'remain covered. The full-capacity case uses one real signing request, 4095 production commit '
        'calls and three mTLS replays, not 4096 HTTP signing requests. Fifty unchanged independent Node '
        'checks are reused after source/log hash checks.',
        'The portable auditor checks original probe fragments and frozen service sources, the retained '
        'before/after observations, test diagnostics/counts, log hashes and JAR pins. It does not rerun '
        'network requests or independently decode raw signature receipts. The one-second fallback under '
        'adverse response backpressure is not separately benchmarked by these tests.',
        'All 307 tracked Java module files and both exact JARs remain unchanged; prior 740-test builds '
        'are reused, and no Maven/Minecraft/P11 suite was rerun. All tracked owned service/coordinator '
        'processes have exited and temporary credentials are removed. Shared-host synthetic clients '
        'and controlled SIGTERM do not establish real organization identity/custody, human, machine '
        'power-loss or Minecraft performance acceptance. Real settlement remains disabled.'
    ]
}
copies = []
def copy(source, target):
    source = Path(source)
    assert source.is_file() and not source.is_symlink(), source
    copies.append((source, out / target, sha(source)))

for name in ['shutdown-probe.test-fragment.mjs', 'before-probe.json', 'before-probe.log',
             'after-probe.json', 'after-probe.log', 'targeted.log', 'source-freeze.json', 'verification.json',
             'runner.log', 'java21-signing.log', 'java25-signing.log', 'java-build-reuse.json', 'node-reuse.json', 'boundaries.log']:
    copy(work / name, name)
for label in ['before', 'after']:
    for path in sorted((work / f'{label}-source').iterdir()):
        if path.name != 'probe.test.mjs':
            expected = subprocess.check_output(['git', 'show', '577c928:scripts/' + path.name], cwd=root) if label == 'before' else (root / 'scripts' / path.name).read_bytes()
            assert path.read_bytes() == expected
        copy(path, f'{label}-source/' + path.name)
for source, digest in verification['source_sha256'].items():
    assert sha(root / source) == digest
    assert subprocess.check_output(['git', 'show', head + ':' + source], cwd=root) == (root / source).read_bytes()
    copy(root / source, 'source/' + source)
for name, target in [
    ('verify_signer_shutdown_20261125.py', 'verify_signer_shutdown_20261125.py'),
    ('archive_signer_shutdown_20261125.py', 'archive_signer_shutdown_20261125.py'),
    ('audit_signer_shutdown_20261125.py', 'portable-auditor.py')]:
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
