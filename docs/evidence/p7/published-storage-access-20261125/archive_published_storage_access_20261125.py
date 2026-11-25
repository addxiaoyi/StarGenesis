from pathlib import Path
import datetime
import hashlib
import json
import shutil
import subprocess
import sys
import cryptography

root = Path('/home/add/stargenesis'); work = root / '.work'
out = root / 'docs/evidence/p7/published-storage-access-20261125'
assert not out.exists() and not out.with_suffix('.json').exists()
sha = lambda path: hashlib.sha256(Path(path).read_bytes()).hexdigest()
expected = {21: '5c1f4f2ceb000072751e9f9a45552b2dc031298ffbd07bc3d3a0c887d3d9631f',
            25: '8de5cdc5b6f5740513e61641a45875fae8ddbecf7f31e841a2f5a724d36d60e8'}
builds = json.loads((work / 'published-storage-access-build-sequence-20261125.json').read_text())
state = json.loads((work / 'published-storage-access-runtime-sequence-20261125.json').read_text())
for record in [builds, state]:
    assert record['passed'] and record['lifecycle'] == 'completed'
    assert not Path('/proc', str(record['worker_pid'])).exists()
copies = []


def copy(source, destination):
    source = Path(source); assert source.is_file(), source
    copies.append((source, out / destination, sha(source)))


summary = {
    'phase': 'P7 published catalog access, path identity and signed approval recovery',
    'created_at': datetime.datetime.now(datetime.timezone.utc).isoformat(),
    'base_commit': 'f527d70', 'implementation_commit': '3126ffa',
    'new_tests': 19, 'targeted_tests': 73, 'node_tests': 49, 'builds': {}, 'runtime': [],
    'independent_crypto': {'library': 'Python cryptography', 'version': cryptography.__version__},
    'scope': [
        'Old review-storage JAR falsely returns empty/missing releases and exact dependencies under parent '
        'traversal denial, uses UncheckedIOException for an unreadable identity directory, treats a regular '
        'catalog path or linked identity as empty, follows identity links on exact lookup, and accepts a '
        'renamed valid record in listings. These local probes preserve original bytes; no external exploit '
        'or unauthorized publication was observed.',
        'PublishedDesignStore validates the catalog and hashed identity directories without following links, '
        'uses checked absence and bounded reads, normalizes stream traversal IO errors, and binds every '
        'read document to its ID/version/content-hash path. Catalog identity enumeration is bounded. '
        'Repeated identical seeds at the per-design version limit remain valid; new versions are refused.',
        'Nineteen new tests cover permission faults, root/identity/record links, wrong path types, '
        'invalid sizes, renamed or misplaced releases, first publication and full-version idempotency. '
        'Only PublishedDesignStore and its nested Publication class differ in the new JAR.',
        'Paper/Folia each pass 140 checks: 45 published-storage checks plus 95 trust/review/recovery checks. '
        'Live catalog/identity/record access faults and links reject listing, decision status, dependency '
        'import and signed recovery; a renamed release is rejected. Repair preserves the dependency and '
        'immutable approval, followed by successful signed publication and normal restart recovery.',
        'Independent review verifies twelve published snapshots, eight review snapshots, eight key snapshots, '
        'eight Ed25519 decisions and six signed packages. All fourteen final release content hashes and '
        'ID/version/hash paths are independently recomputed without loading plugin classes.',
        'The 49 unchanged Node checks reuse their previous passing log with source/module hashes. '
        'Full Java verify and 28 Java-dependent signing/mTLS checks rerun on each JDK.',
        'Shared host, offline reviewers, six normal server exits, real settlement disabled. No human, '
        'physical power-loss or isolated performance acceptance. The older frozen P11 queue continues unchanged.'
    ],
    'owned_coordinators_confirmed_exited': [builds['worker_pid'], state['worker_pid']]
}
for jdk, digest in expected.items():
    prefix = f'published-storage-access-java{jdk}-20261125'
    row = json.loads((work / (prefix + '.json')).read_text())
    assert row['plugin_sha256'] == digest == sha(work / f'published-storage-access-java{jdk}.jar')
    assert row['counts'] == dict(tests=604, failures=0, errors=0, skipped=0) and row['signing_checks'] == 28
    summary['builds'][str(jdk)] = row
    for suffix in ['.json', '-verify.log', '-signing.log']: copy(work / (prefix + suffix), f'java{jdk}{suffix}')
assert sha(root / 'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar') == expected[21]
assert len(state['runs']) == 2 and state['plugin_sha256'] == expected[21]
for run in state['runs']:
    assert run['passed'] and run['exit_code'] == 0 and run['checks'] == 140
    kind = run['kind']; directory = work / f'published-storage-access-runtime-{kind}-20261125'
    raw = json.loads(directory.with_suffix('.json').read_text())
    assert raw['passed'] and not raw.get('error') and not raw.get('cleanup_error')
    assert all(raw['checks'].values()) and raw['plugin_sha256'] == expected[21]
    assert len(raw['restarts']) == 3 and all(r['exit_code'] == 0 and r['ready'] for r in raw['restarts'])
    pids = [run['worker_pid']] + [r['pid'] for r in raw['restarts']]
    assert all(not Path('/proc', str(pid)).exists() for pid in pids)
    independent = work / f'published-storage-access-{kind}-independent-review-20261125.json'
    summary['runtime'].append({'kind': kind, 'passed': True, 'checks': 140,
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
           'note': 'Include the published store builds, local probes and Paper/Folia runtime in the final '
                   'frozen protocol-task P11 archive. No new long benchmark was launched.'}
overlap_path = work / 'p11-protocol-tasks-overlap-published-storage-access-20261125.json'
assert not overlap_path.exists(); overlap_path.write_text(json.dumps(overlap, indent=2) + '\n')
copy(overlap_path, 'overlap.json')
for name in ['published-storage-access-build-sequence-20261125.json',
             'published-storage-access-runtime-sequence-20261125.json', 'verify_published_storage_access_20261125.py', 'run_published_storage_access_runtime_20261125.py',
             'archive_published_storage_access_20261125.py']:
    copy(work / name, name)
copy(work / 'review_published_storage_access_20261125.py', 'independent-review.py')
copy(work / 'audit_published_storage_access_20261125.py', 'portable-auditor.py')
for name in ['PublishedStorageAccessProbe.java', 'before-probe.log', 'after-probe.log', 'observation.json']:
    copy(work / 'published-storage-access-probe-20261125' / name, 'probe/' + name)
copy(work / 'trust-storage-access-node-20261125.log', 'probe/node-tests.log')
copy(work / 'published-storage-access-node-reuse-20261125.json', 'node-reuse.json')
for source, target in [('targeted-20261125', 'targeted-java21'),
                        ('boundaries-20261125', 'boundaries')]:
    copy(work / ('published-storage-access-' + source + '.log'), 'probe/' + target + '.log')
sources = set(builds['source_sha256']) | set(state['source_sha256']) | {
    'stargenesis-paper/src/main/java/dev/stargenesis/paper/BoundedFileReader.java',
    'stargenesis-paper/src/main/java/dev/stargenesis/paper/ArenaReviewQueue.java',
    'stargenesis-design/src/main/java/dev/stargenesis/design/DesignExchange.java',
    'stargenesis-design/src/main/java/dev/stargenesis/design/ArenaReviewSignature.java'}
for name in sorted(sources):
    assert subprocess.check_output(['git', 'show', '3126ffa:' + name], cwd=root) == (root / name).read_bytes()
    if name in builds['source_sha256']: assert sha(root / name) == builds['source_sha256'][name]
    if name in state['source_sha256']: assert sha(root / name) == state['source_sha256'][name]
    copy(root / name, 'source/' + name)
for source, target, digest in copies:
    assert sha(source) == digest
    target.parent.mkdir(parents=True, exist_ok=True); shutil.copy2(source, target)
for name in ['PublishedDesignStore']:
    source = 'stargenesis-paper/src/main/java/dev/stargenesis/paper/' + name + '.java'
    target = out / 'probe/before-source' / (name + '.java'); target.parent.mkdir(parents=True, exist_ok=True)
    target.write_bytes(subprocess.check_output(['git', 'show', 'f527d70:' + source], cwd=root))
summary['files'] = {str(path.relative_to(out)): sha(path) for path in sorted(out.rglob('*')) if path.is_file()}
(out / 'manifest.json').write_text(json.dumps(summary['files'], indent=2) + '\n')
out.with_suffix('.json').write_text(json.dumps(summary, indent=2) + '\n')
print(json.dumps({'summary': str(out.with_suffix('.json')), 'files': len(summary['files'])}))
