from pathlib import Path
import datetime, hashlib, json, os, platform, shutil, subprocess

root = Path('/home/add/stargenesis')
work = root / '.work/signer-special-files-20261125'
out = root / 'docs/evidence/p10/signer-special-files-20261125'
assert not out.exists() and not out.with_suffix('.json').exists()
sha = lambda path: hashlib.sha256(Path(path).read_bytes()).hexdigest()
verification = json.loads((work / 'verification.json').read_text())
assert verification['lifecycle'] == 'completed' and verification['passed']
pids = [verification['worker_pid']] + [r['worker_pid'] for r in verification['runs']]
probes = {name: json.loads((work / f'{name}.json').read_text()) for name in ['before', 'after']}
for probe in probes.values():
    assert probe['temporary_fixtures_removed']
    pids.extend(r['pid'] for r in probe['scenarios'])
for log in ['targeted.log', 'java21-signing.log', 'java25-signing.log']:
    for line in (work / log).read_text().splitlines():
        if line.startswith('# {"namedPipeFault":'):
            value = json.loads(line[2:])
            pids.append(value['processPid'])
            if 'recoveryProcessPid' in value:
                pids.append(value['recoveryProcessPid'])
pids = sorted(set(pids))
assert all(not Path('/proc', str(pid)).exists() for pid in pids)
for pattern in ['sg-organization-signing-*', 'sgdesign-fifo-*', 'sg-special-file-probe-*', 'sgdesign-interop-*']:
    assert not list(Path('/tmp').glob(pattern)), pattern
head = subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=root, text=True).strip()
summary = {
    'phase': 'P10 reject FIFO inputs before synchronous opens can block the signer',
    'created_at': datetime.datetime.now(datetime.timezone.utc).isoformat(),
    'base_commit': '0852efb', 'implementation_commit': head,
    'new_tests': 5, 'targeted_tests': 6, 'node_tests': 50,
    'signer_tests_per_jdk': 34, 'signing_and_interop_per_jdk': 44,
    'source_sha256': verification['source_sha256'],
    'observed_owned_processes_exited': pids,
    'temporary_credentials_and_probe_directories_removed': True,
    'environment': {'node': subprocess.check_output(['node', '--version'], text=True).strip(),
                    'python': platform.python_version(), 'platform': platform.system(), 'uid': os.getuid()},
    'java_build_reused': json.loads((work / 'java-build-reuse.json').read_text()),
    'scope': [
        'The baseline readBoundedFile opens with O_RDONLY before checking the opened descriptor type. '
        'A real POSIX FIFO without a writer blocks the bounded-file helper, signer configuration loading '
        'and offline receipt audit. Each probe remains blocked until its 2-second child deadline, then '
        'the probe kills and reaps only its own child. This is a controlled denial-of-service reproduction, '
        'not an external incident or a hardware power-loss test.',
        'The shared file reader and the separate streaming validator-JAR digest reader now include '
        'O_NONBLOCK when available, retain O_NOFOLLOW and inspect fstat before reading. The opened '
        'descriptor must still be a regular file within its existing bounds. All three probes exit '
        'with explicit rejection after the change; the FIFO paths remain intact.',
        'Five added tests cover a bounded FIFO read, six FIFO provisioning inputs (configuration, TLS key, '
        'server certificate, client CA, author key and validator JAR), live receipt and JAR replacement, '
        'and FIFO lock replacement during shutdown. Child deadlines prevent a regression from hanging '
        'the test runner. The previous owned-process SIGKILL case reuses the same child service helper '
        'and remains covered in the six targeted checks.',
        'Live receipt/JAR scenarios use actual mTLS against separate Node processes: the signing request '
        'gets 503 without a signature, GET /v1/keys still returns 200, the original file bytes remain '
        'preserved, the original request retries exactly after repair and the next operation is sequence 2. '
        'FIFO lock shutdown exits with code 1 and preserves the unexpected path; only after observing '
        'owned process exit does the fixture restore and explicitly remove its stale lock, restart and '
        'replay the exact durable result. Production does not automatically remove stale locks.',
        'All 50 independent Node checks are rerun because the shared reader changed. Java 21 and Java 25 '
        'each pass 34 signer plus 10 interop checks, including recovery-anchor cases, 512 large records '
        'under 64 MiB old-space and full 4096-record retries/offline audits. The capacity HTTP test uses '
        'one true signing request and 4095 production commit calls, followed by three real mTLS retries.',
        'The portable auditor checks the retained pre/post timeout observations, source hashes, mTLS '
        'diagnostics, test counts and artifact pins. It does not rerun requests or independently decode '
        'signed receipts. Source archives contain no private keys, certificates or service configuration secrets.',
        'All 307 tracked Java module files match f1dda50 and the exact Java 21/25 JAR hashes remain unchanged. '
        'The earlier 740-test Java builds are reused; Maven/Minecraft were not rerun. Linux synthetic fixtures '
        'on the shared host only: no Windows FIFO, generic filesystem latency, production organizational '
        'identity/custody, physical power-loss or P11 performance acceptance. Real settlement remains disabled.'
    ]
}
copies = []
def copy(source, target):
    source = Path(source)
    assert source.is_file() and not source.is_symlink(), source
    copies.append((source, out / target, sha(source)))

for name in ['probe.py', 'before.json', 'before.stderr', 'after.json', 'after.stderr', 'targeted.log',
             'source-freeze.json', 'verification.json', 'runner.log', 'node.log', 'java21-signing.log',
             'java25-signing.log', 'java-build-reuse.json', 'boundaries.log']:
    copy(work / name, name)
for path in sorted((work / 'before-source').iterdir()):
    assert subprocess.check_output(['git', 'show', '0852efb:scripts/' + path.name], cwd=root) == path.read_bytes()
    copy(path, 'before-source/' + path.name)
for source, digest in verification['source_sha256'].items():
    assert sha(root / source) == digest
    assert subprocess.check_output(['git', 'show', head + ':' + source], cwd=root) == (root / source).read_bytes()
    copy(root / source, 'source/' + source)
for name, target in [
    ('verify_signer_special_files_20261125.py', 'verify_signer_special_files_20261125.py'),
    ('archive_signer_special_files_20261125.py', 'archive_signer_special_files_20261125.py'),
    ('audit_signer_special_files_20261125.py', 'portable-auditor.py')]:
    copy(root / '.work' / name, target)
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
