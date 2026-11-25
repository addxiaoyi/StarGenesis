from pathlib import Path
import datetime
import hashlib
import json
import shutil
import subprocess
import sys
import cryptography

root = Path('/home/add/stargenesis'); work = root / '.work'
out = root / 'docs/evidence/p7/review-storage-access-20261125'
assert not out.exists() and not out.with_suffix('.json').exists()
sha = lambda path: hashlib.sha256(Path(path).read_bytes()).hexdigest()
expected = {21: 'f83417c5259bc0f98dbaa22518eab757cbb8fc08cd2dc9c26dc9730fcb45653b',
            25: 'c171bc1461395d4889bb7f479506ae8d116e4604751717a59d6c760e1886cbeb'}
builds = json.loads((work / 'review-storage-access-build-sequence-20261125.json').read_text())
state = json.loads((work / 'review-storage-access-runtime-sequence-20261125.json').read_text())
for record in [builds, state]:
    assert record['passed'] and record['lifecycle'] == 'completed'
    assert not Path('/proc', str(record['worker_pid'])).exists()
copies = []


def copy(source, destination):
    source = Path(source); assert source.is_file(), source
    copies.append((source, out / destination, sha(source)))


summary = {
    'phase': 'P7 pending submission and decision access errors with signed recovery',
    'created_at': datetime.datetime.now(datetime.timezone.utc).isoformat(),
    'base_commit': '7753d2e', 'implementation_commit': 'e3dab6e',
    'new_tests': 15, 'targeted_tests': 74, 'node_tests': 49, 'builds': {}, 'runtime': [],
    'independent_crypto': {'library': 'Python cryptography', 'version': cryptography.__version__},
    'scope': [
        'Old trust-storage JAR falsely reports empty pending/decision lists and absent decisions under '
        'parent traversal denial. Recovery reports no persisted approval although it remains intact. '
        'The local probe observes no overwritten decision, unauthorized approval or external exploit.',
        'ArenaReviewQueue now checks absence and uses bounded non-following reads for submissions and '
        'decisions. Listed or required records that disappear fail; missing queues retain initial empty behavior. '
        'Only ArenaReviewQueue and its nested classes change in this plugin build.',
        'Fifteen new tests cover parent/record directory traversal, unreadable files, readable/dangling '
        'links, invalid sizes, preserved signed recovery and first submission. Existing v1/v2/v3 review '
        'compatibility and signed trust revocation tests pass.',
        'Paper/Folia each pass 95 checks: 32 review-storage checks plus the preceding 63 trust-storage '
        'and signed publication recovery checks. No faulty query returns unknown/empty; failed recovery '
        'and resubmission preserve original signed decisions and submissions. Each server exits normally three times.',
        'Eight review snapshots, eight key snapshots, eight signed decisions and six signed packages '
        'receive independent binary/checksum and Ed25519 verification without production classes.',
        'The unchanged 49 Node checks reuse the previous result after exact module/source comparison; '
        'full Java verify and 28 Java-dependent interoperability/mTLS checks rerun on each JDK.',
        'Shared host, offline reviewer, no human/physical power-loss/isolated performance acceptance. '
        'Real settlement remains disabled. The frozen P11 protocol-task queue uses an older JAR and '
        'continues unchanged; no new long benchmark is launched.'
    ],
    'owned_coordinators_confirmed_exited': [builds['worker_pid'], state['worker_pid']]
}
for jdk, digest in expected.items():
    prefix = f'review-storage-access-java{jdk}-20261125'
    row = json.loads((work / (prefix + '.json')).read_text())
    assert row['plugin_sha256'] == digest == sha(work / f'review-storage-access-java{jdk}.jar')
    assert row['counts'] == dict(tests=585, failures=0, errors=0, skipped=0) and row['signing_checks'] == 28
    summary['builds'][str(jdk)] = row
    for suffix in ['.json', '-verify.log', '-signing.log']: copy(work / (prefix + suffix), f'java{jdk}{suffix}')
assert sha(root / 'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar') == expected[21]
assert len(state['runs']) == 2 and state['plugin_sha256'] == expected[21]
for run in state['runs']:
    assert run['passed'] and run['exit_code'] == 0 and run['checks'] == 95
    kind = run['kind']; directory = work / f'review-storage-access-runtime-{kind}-20261125'
    raw = json.loads(directory.with_suffix('.json').read_text())
    assert raw['passed'] and not raw.get('error') and not raw.get('cleanup_error')
    assert all(raw['checks'].values()) and raw['plugin_sha256'] == expected[21]
    assert len(raw['restarts']) == 3 and all(r['exit_code'] == 0 and r['ready'] for r in raw['restarts'])
    pids = [run['worker_pid']] + [r['pid'] for r in raw['restarts']]
    assert all(not Path('/proc', str(pid)).exists() for pid in pids)
    independent = work / f'review-storage-access-{kind}-independent-review-20261125.json'
    summary['runtime'].append({'kind': kind, 'passed': True, 'checks': 95,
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
           'final_build': builds, 'runtime': state,
           'performance_queue_snapshot': queue, 'performance_worker_identity_matches': identity,
           'note': 'Include the review queue builds, local probes and Paper/Folia runtime in the final '
                   'frozen protocol-task P11 archive. No new long benchmark was launched.'}
overlap_path = work / 'p11-protocol-tasks-overlap-review-storage-access-20261125.json'
assert not overlap_path.exists(); overlap_path.write_text(json.dumps(overlap, indent=2) + '\n')
copy(overlap_path, 'overlap.json')
for name in ['review-storage-access-build-sequence-20261125.json',
             'review-storage-access-runtime-sequence-20261125.json', 'verify_review_storage_access_20261125.py', 'run_review_storage_access_runtime_20261125.py',
             'archive_review_storage_access_20261125.py']:
    copy(work / name, name)
copy(work / 'review_review_storage_access_20261125.py', 'independent-review.py')
copy(work / 'audit_review_storage_access_20261125.py', 'portable-auditor.py')
for name in ['ReviewStorageAccessProbe.java', 'before-probe.log', 'after-probe.log', 'observation.json']:
    copy(work / 'review-storage-access-probe-20261125' / name, 'probe/' + name)
copy(work / 'trust-storage-access-node-20261125.log', 'probe/node-tests.log')
copy(work / 'review-storage-access-node-reuse-20261125.json', 'node-reuse.json')
for source, target in [('targeted-20261125', 'targeted-java21'),
                        ('boundaries-20261125', 'boundaries')]:
    copy(work / ('review-storage-access-' + source + '.log'), 'probe/' + target + '.log')
sources = set(builds['source_sha256']) | set(state['source_sha256']) | {
    'stargenesis-paper/src/main/java/dev/stargenesis/paper/BoundedFileReader.java',
    'stargenesis-paper/src/main/java/dev/stargenesis/paper/ArenaReviewQueue.java',
    'stargenesis-design/src/main/java/dev/stargenesis/design/DesignExchange.java',
    'stargenesis-design/src/main/java/dev/stargenesis/design/ArenaReviewSignature.java'}
for name in sorted(sources):
    assert subprocess.check_output(['git', 'show', 'e3dab6e:' + name], cwd=root) == (root / name).read_bytes()
    if name in builds['source_sha256']: assert sha(root / name) == builds['source_sha256'][name]
    if name in state['source_sha256']: assert sha(root / name) == state['source_sha256'][name]
    copy(root / name, 'source/' + name)
for source, target, digest in copies:
    assert sha(source) == digest
    target.parent.mkdir(parents=True, exist_ok=True); shutil.copy2(source, target)
for name in ['ArenaReviewQueue']:
    source = 'stargenesis-paper/src/main/java/dev/stargenesis/paper/' + name + '.java'
    target = out / 'probe/before-source' / (name + '.java'); target.parent.mkdir(parents=True, exist_ok=True)
    target.write_bytes(subprocess.check_output(['git', 'show', '7753d2e:' + source], cwd=root))
summary['files'] = {str(path.relative_to(out)): sha(path) for path in sorted(out.rglob('*')) if path.is_file()}
(out / 'manifest.json').write_text(json.dumps(summary['files'], indent=2) + '\n')
out.with_suffix('.json').write_text(json.dumps(summary, indent=2) + '\n')
print(json.dumps({'summary': str(out.with_suffix('.json')), 'files': len(summary['files'])}))
