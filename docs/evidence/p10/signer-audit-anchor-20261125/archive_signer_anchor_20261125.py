from pathlib import Path
import datetime, hashlib, json, os, platform, shutil, subprocess
import cryptography

root = Path('/home/add/stargenesis')
work = root / '.work/signer-audit-anchor-20261125'
out = root / 'docs/evidence/p10/signer-audit-anchor-20261125'
assert not out.exists() and not out.with_suffix('.json').exists()
sha = lambda path: hashlib.sha256(Path(path).read_bytes()).hexdigest()
verification = json.loads((work / 'verification.json').read_text())
assert verification['lifecycle'] == 'completed' and verification['passed']
pids = [verification['worker_pid']] + [row['worker_pid'] for row in verification['runs']]
assert all(not Path('/proc', str(pid)).exists() for pid in pids)
assert not list(Path('/tmp').glob('sg-organization-signing-*'))
assert not list(Path('/tmp').glob('sg-signer-anchor-probe-*'))
head = subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=root, text=True).strip()
proofs = json.loads((work / 'independent-probes.json').read_text())
summary = {
    'phase': 'P10 preserve known signing receipts across recovery reloads',
    'created_at': datetime.datetime.now(datetime.timezone.utc).isoformat(),
    'base_commit': 'e5e33f5', 'implementation_commit': head,
    'new_tests': 3, 'strengthened_existing_tests': 1,
    'targeted_tests': 4, 'signer_tests_per_jdk': 30, 'signing_and_interop_per_jdk': 40,
    'source_sha256': verification['source_sha256'],
    'owned_coordinator_and_workers_exited': pids,
    'temporary_credentials_and_probe_directories_removed': True,
    'environment': {'node': subprocess.check_output(['node', '--version'], text=True).strip(),
                    'python': platform.python_version(), 'cryptography': cryptography.__version__,
                    'uid': os.getuid(), 'platform': platform.system()},
    'java_build_reused': json.loads((work / 'java-build-reuse.json').read_text()),
    'independent_probe_receipts': proofs['receipts_verified'],
    'independent_signed_artifacts': proofs['unique_signed_artifacts'],
    'scope': [
        'Before production code accepts three recovery rollbacks: a failed commit reloads an empty directory and '
        'allows the original request ID with a conflicting request digest to be issued again at sequence 1; '
        'a two-record chain reloads as its one-record prefix; and an otherwise valid two-record rewritten chain '
        'replaces the original head. Temporary, synthetic fixtures only.',
        'Reload now verifies every previously indexed identity retains its checksum before publishing a new index. '
        'Rejected reloads preserve the prior index/head and keep signing unavailable. The same probe rejects all '
        'three states and restores exact original results after original receipt bytes return.',
        'Three new real-mTLS regressions cover the failed-commit empty ledger, shorter prefix and valid divergent '
        'chain, including repeated reloads/retries, conflicting request digests, new requests and restoration. An existing '
        'directory-fsync failure test now starts with an acknowledged receipt and verifies unchanged reload and '
        'valid extension, withholding the new result until synchronization succeeds. No machine power loss is simulated.',
        'The in-memory anchor applies only to reloads in the same process. A separate unanchored ledger accepts '
        'the valid alternate chains in the regression, documenting the continued need for an independent external '
        'head/count across fresh startup. This is not a remote append-only or hostile-operator audit guarantee.',
        'Java 21 and 25 each pass 30 signer plus 10 interoperability tests. Existing large-receipt, 64 MiB old-space '
        'and 4096-record capacity/restart/replay/offline-anchor cases pass. Capacity HTTP tests use one real signing '
        'request and 4095 production API commits, then three actual mTLS replays, not 4096 HTTP signing requests.',
        'Independent Python verifies 19 raw receipt files, their checksums and embedded Ed25519 signatures '
        '(8 distinct signed artifacts), recomputes canonical design hashes, and checks original and rewritten chains. '
        'Fifteen receipts belong to completed before/after probes; four preserve the incomplete initial probe. '
        'The first probe incorrectly restored a removed receipt with mode 0644 and the production reader correctly '
        'rejected it. Its script, empty report, partial receipts and failure explanation remain archived.',
        'A preparation attempt enumerated the wrong Java module name and stopped before tests. The corrected '
        'enumeration checks all 307 tracked module files against f1dda50 and both exact validator JAR hashes. '
        'Prior 740-test builds and 49 independent Node checks are reused after source/log checks; no Maven or '
        'Minecraft suite is claimed rerun. Shared host, synthetic identities, no deployment, real identity/custody '
        'or physical power-loss acceptance; real settlement remains disabled.'
    ]
}
copies = []
def copy(source, target):
    source = Path(source)
    assert source.is_file() and not source.is_symlink(), source
    copies.append((source, out / target, sha(source)))

for name in ['probe.mjs', 'probe-initial.mjs', 'probe-initial-failure.json', 'before.json',
             'before-v2.json', 'before-v2.stderr', 'after.json', 'after.stderr', 'targeted.log',
             'source-freeze.json', 'setup-attempt01.json', 'verification.json', 'verification-runner.log',
             'java21-signing.log', 'java25-signing.log', 'independent-probes.json',
             'java-build-reuse.json', 'node-reuse.json', 'boundaries.log']:
    copy(work / name, name)
for directory in ['before', 'before-v2', 'after', 'before-source']:
    for path in sorted((work / directory).iterdir()):
        if directory == 'before-source':
            assert subprocess.check_output(['git', 'show', 'e5e33f5:scripts/' + path.name], cwd=root) == path.read_bytes()
        copy(path, directory + '/' + path.name)
for source, digest in verification['source_sha256'].items():
    assert sha(root / source) == digest
    assert subprocess.check_output(['git', 'show', head + ':' + source], cwd=root) == (root / source).read_bytes()
    copy(root / source, 'source/' + source)
copy(root / '.work/verify_signer_audit_anchor_20261125.py', 'verify_signer_audit_anchor_20261125.py')
copy(root / '.work/archive_signer_anchor_20261125.py', 'archive_signer_anchor_20261125.py')
copy(root / '.work/audit_signer_anchor_20261125.py', 'portable-auditor.py')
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
