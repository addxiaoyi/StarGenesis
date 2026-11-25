from pathlib import Path
import datetime
import hashlib
import json
import shutil
import subprocess
import sys
import cryptography

root = Path('/home/add/stargenesis'); work = root / '.work'
out = root / 'docs/evidence/p7/trust-storage-access-20261125'
assert not out.exists() and not out.with_suffix('.json').exists()
sha = lambda path: hashlib.sha256(Path(path).read_bytes()).hexdigest()
expected = {21: 'c9356dbc9476eba8801839787e215c4f1f1f9b31e12c705e8a982e258b53658f',
            25: '9658cbba36c9b15a901a1cfd365fb1897445e2899e11b441462207c0c5859f5f'}
builds = json.loads((work / 'trust-storage-access-final-build-sequence-20261125.json').read_text())
initial = json.loads((work / 'trust-storage-access-build-sequence-20261125.json').read_text())
state = json.loads((work / 'trust-storage-access-runtime-sequence-20261125.json').read_text())
for record in [builds, initial, state]:
    assert record['passed'] and record['lifecycle'] == 'completed'
    assert not Path('/proc', str(record['worker_pid'])).exists()
copies = []


def copy(source, destination):
    source = Path(source); assert source.is_file(), source
    copies.append((source, out / destination, sha(source)))


summary = {
    'phase': 'P7 publisher/reviewer trust storage access errors and signed review recovery',
    'created_at': datetime.datetime.now(datetime.timezone.utc).isoformat(),
    'base_commit': '558e47d', 'implementation_commit': '873e9a7',
    'new_tests': 20, 'targeted_tests': 46, 'node_tests': 49, 'builds': {}, 'runtime': [],
    'independent_crypto': {'library': 'Python cryptography', 'version': cryptography.__version__},
    'scope': [
        'Old arena-storage JAR returns empty lists and absent keys under parent-directory search denial; '
        'revocation falsely returns absent while the original key is retained after repair. This is an '
        'observed local storage/diagnostic failure, not an untrusted signature acceptance or external exploit.',
        'Both trust stores now distinguish explicit absence from access errors. Trust/revoke refuse '
        'non-regular target records; ordinary corrupted or unreadable records remain revocable. '
        'The signed rejection command catches key-read state failures and reports a normal error reply.',
        'The final JAR changes only the two trust stores, their nested record classes, and ArenaRulesetMenu. '
        'Record formats and signed-decision trust revocation semantics are retained.',
        'Paper/Folia each exercise parent and trust-directory traversal faults, record read failures, '
        'write failures, readable/dangling record links, successful revocation/retrust, and signed '
        'import/approve/reject refusal. Existing publication write-fault and restart recovery checks also pass.',
        'Eight key snapshots, eight persisted review decisions and six signed design packages receive '
        'independent binary/checksum and Ed25519 verification without loading production classes.',
        'An initial two-store-only build passed both JDK suites before the rejection reply catch was added. '
        'Final builds and both runtime checks use the complete implementation; preliminary build records are retained.',
        'Shared local host, one offline reviewer per server, six normal JVM exits, real settlement disabled. '
        'No human, physical power-loss or isolated performance acceptance. The frozen P11 queue continues unchanged '
        'on an older protocol-task JAR and cannot supply performance evidence for this build.'
    ],
    'owned_coordinators_confirmed_exited': [builds['worker_pid'], initial['worker_pid'], state['worker_pid']]
}
for jdk, digest in expected.items():
    prefix = f'trust-storage-access-final-java{jdk}-20261125'
    row = json.loads((work / (prefix + '.json')).read_text())
    assert row['plugin_sha256'] == digest == sha(work / f'trust-storage-access-final-java{jdk}.jar')
    assert row['counts'] == dict(tests=570, failures=0, errors=0, skipped=0) and row['signing_checks'] == 28
    summary['builds'][str(jdk)] = row
    for suffix in ['.json', '-verify.log', '-signing.log']: copy(work / (prefix + suffix), f'java{jdk}{suffix}')
    for suffix in ['.json', '-verify.log', '-signing.log']:
        copy(work / f'trust-storage-access-java{jdk}-20261125{suffix}', f'preliminary/java{jdk}{suffix}')
assert sha(root / 'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar') == expected[21]
assert len(state['runs']) == 2 and state['plugin_sha256'] == expected[21]
for run in state['runs']:
    assert run['passed'] and run['exit_code'] == 0 and run['checks'] == 63
    kind = run['kind']; directory = work / f'trust-storage-access-runtime-{kind}-20261125'
    raw = json.loads(directory.with_suffix('.json').read_text())
    assert raw['passed'] and not raw.get('error') and not raw.get('cleanup_error')
    assert all(raw['checks'].values()) and raw['plugin_sha256'] == expected[21]
    assert len(raw['restarts']) == 3 and all(r['exit_code'] == 0 and r['ready'] for r in raw['restarts'])
    pids = [run['worker_pid']] + [r['pid'] for r in raw['restarts']]
    assert all(not Path('/proc', str(pid)).exists() for pid in pids)
    independent = work / f'trust-storage-access-{kind}-independent-review-20261125.json'
    summary['runtime'].append({'kind': kind, 'passed': True, 'checks': 63,
        'owned_pids_confirmed_exited': pids, 'independent_review': json.loads(independent.read_text())})
    copy(independent, kind + '/independent-review.json')
    copy(directory.with_suffix('.json'), kind + '/result.json')
    copy(work / (directory.name + '-launch.log'), kind + '/launch.log')
    for name in ['server.log', 'commands.log']: copy(directory / name, kind + '/' + name)
    for subpath in ['fixtures', 'plugins/StarGenesis/design-trust', 'plugins/StarGenesis/arena-review-trust',
                    'plugins/StarGenesis/arena-reviews', 'plugins/StarGenesis/published-designs']:
        for path in (directory / subpath).rglob('*'):
            if path.is_file(): copy(path, kind + '/' + str(path.relative_to(directory)))
    assert 'allow-real-settlement: false' in (directory / 'plugins/StarGenesis/config.yml').read_text()
queue = json.loads((work / 'p11-protocol-tasks-sequence-20261125.json').read_text())
pid = queue['worker_pid']; stat = Path('/proc', str(pid), 'stat')
identity = stat.exists() and int(stat.read_text().split()[21]) == 254344719
assert identity and queue['lifecycle'] == 'running'
for name, digest in queue['frozen_tools'].items(): assert sha(name) == digest
assert sha(work / 'p11-protocol-tasks-java21.jar') == queue['plugin_sha256']
overlap = {'recorded_at': datetime.datetime.now(datetime.timezone.utc).isoformat(),
           'preliminary_build': initial, 'final_build': builds, 'runtime': state,
           'performance_queue_snapshot': queue, 'performance_worker_identity_matches': identity,
           'note': 'Include both trust build sequences, local probes and Paper/Folia runtime in the final '
                   'frozen protocol-task P11 archive. The before probe at 19:01 UTC is also mentioned in '
                   'the arena-storage overlap record. No new long benchmark was launched.'}
overlap_path = work / 'p11-protocol-tasks-overlap-trust-storage-access-20261125.json'
assert not overlap_path.exists(); overlap_path.write_text(json.dumps(overlap, indent=2) + '\n')
copy(overlap_path, 'overlap.json')
for name in ['trust-storage-access-build-sequence-20261125.json', 'trust-storage-access-final-build-sequence-20261125.json',
             'trust-storage-access-runtime-sequence-20261125.json', 'verify_trust_storage_access_20261125.py',
             'verify_trust_storage_access_final_20261125.py', 'run_trust_storage_access_runtime_20261125.py',
             'archive_trust_storage_access_20261125.py']:
    copy(work / name, name)
copy(work / 'review_trust_storage_access_20261125.py', 'independent-review.py')
copy(work / 'audit_trust_storage_access_20261125.py', 'portable-auditor.py')
for name in ['TrustStorageAccessProbe.java', 'before-probe.log', 'after-probe.log', 'observation.json']:
    copy(work / 'trust-storage-access-probe-20261125' / name, 'probe/' + name)
for source, target in [('targeted-20261125', 'targeted-java21'), ('node-20261125', 'node-tests'),
                        ('boundaries-20261125', 'boundaries')]:
    copy(work / ('trust-storage-access-' + source + '.log'), 'probe/' + target + '.log')
sources = set(builds['source_sha256']) | set(state['source_sha256']) | {
    'stargenesis-paper/src/main/java/dev/stargenesis/paper/BoundedFileReader.java',
    'stargenesis-paper/src/main/java/dev/stargenesis/paper/ArenaReviewQueue.java',
    'stargenesis-design/src/main/java/dev/stargenesis/design/DesignExchange.java',
    'stargenesis-design/src/main/java/dev/stargenesis/design/ArenaReviewSignature.java'}
for name in sorted(sources):
    assert subprocess.check_output(['git', 'show', '873e9a7:' + name], cwd=root) == (root / name).read_bytes()
    if name in builds['source_sha256']: assert sha(root / name) == builds['source_sha256'][name]
    if name in state['source_sha256']: assert sha(root / name) == state['source_sha256'][name]
    copy(root / name, 'source/' + name)
for source, target, digest in copies:
    assert sha(source) == digest
    target.parent.mkdir(parents=True, exist_ok=True); shutil.copy2(source, target)
for name in ['DesignSigningTrustFileStore', 'ArenaReviewTrustFileStore', 'ArenaRulesetMenu']:
    source = 'stargenesis-paper/src/main/java/dev/stargenesis/paper/' + name + '.java'
    target = out / 'probe/before-source' / (name + '.java'); target.parent.mkdir(parents=True, exist_ok=True)
    target.write_bytes(subprocess.check_output(['git', 'show', '558e47d:' + source], cwd=root))
summary['files'] = {str(path.relative_to(out)): sha(path) for path in sorted(out.rglob('*')) if path.is_file()}
(out / 'manifest.json').write_text(json.dumps(summary['files'], indent=2) + '\n')
out.with_suffix('.json').write_text(json.dumps(summary, indent=2) + '\n')
print(json.dumps({'summary': str(out.with_suffix('.json')), 'files': len(summary['files'])}))
