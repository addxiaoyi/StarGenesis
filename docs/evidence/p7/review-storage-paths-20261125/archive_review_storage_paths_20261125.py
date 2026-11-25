from pathlib import Path
import datetime
import hashlib
import json
import shutil
import subprocess
import cryptography

root = Path('/home/add/stargenesis'); work = root / '.work'
out = root / 'docs/evidence/p7/review-storage-paths-20261125'
assert not out.exists() and not out.with_suffix('.json').exists()
sha = lambda path: hashlib.sha256(Path(path).read_bytes()).hexdigest()
expected = {21: '1190f247a064c376f879d4e63eb50b25f12783fbdcc9c4c662de03a1c569cdca',
            25: 'cd23fbab6d819f9d6f99d7239cb63a6fc0bba5524f3af733ccf340839c852b27'}
builds = json.loads((work / 'review-storage-paths-build-sequence-20261125.json').read_text())
state = json.loads((work / 'review-storage-paths-runtime-sequence-20261125.json').read_text())
for record in [builds, state]:
    assert record['passed'] and record['lifecycle'] == 'completed'
    assert not Path('/proc', str(record['worker_pid'])).exists()
copies = []


def copy(source, destination):
    source = Path(source); assert source.is_file() and not source.is_symlink(), source
    copies.append((source, out / destination, sha(source)))


summary = {
    'phase': 'P7 review directory validation and terminal decision cleanup preservation',
    'created_at': datetime.datetime.now(datetime.timezone.utc).isoformat(),
    'base_commit': 'fb549cd', 'implementation_commit': '7ca8196', 'runtime_source_commit': '911a312',
    'new_tests': 41, 'targeted_tests': 90, 'node_tests_reused': 49, 'builds': {}, 'runtime': [],
    'independent_crypto': {'library': 'Python cryptography', 'version': cryptography.__version__},
    'scope': [
        'Seven isolated probes against the previous exact relay-storage JAR demonstrate linked parent '
        'queries/resubmission and decision lookup, plus published approval cleanup removing records '
        'through a linked pending directory or removing a record symlink/empty directory. All temporary '
        'probe fixtures are removed; no external exploit is claimed.',
        'ArenaReviewQueue checks plugin-data, arena-reviews and pending/decisions directory components '
        'before reads, writes and terminal cleanup. Cleanup accepts only a regular file or explicit absence; '
        'new immutable writes reject occupied targets and lazy directory IO errors become IOException. '
        'Only ArenaReviewQueue and its nested classes change in the plugin JAR.',
        'Forty-one new tests cover four directory components with readable/dangling links or a file, '
        'first submission through an invalid component, signed/legacy approval and rejection cleanup '
        'with record links or empty directories, and absent queue/cleanup directories without creation.',
        'Paper and Folia each pass 208 real command checks: 68 new checks across 18 path faults plus '
        '140 trust/review/publication access and normal restart checks. Fresh approval/rejection, new '
        'submission, persisted approval recovery, terminal cleanup and retries preserve original bytes '
        'during faults and complete after restoration.',
        'Independent decoding verifies 304 path snapshots, eight review snapshots, twelve publication '
        'snapshots, eight trust snapshots, sixteen signed decisions, fourteen signed design packages '
        'and eighteen published paths/content hashes across both servers. Rejection reasons are ASCII '
        'fixture text. No production decoder or Minecraft process is used by the portable auditor.',
        'Both JDKs pass 740 tests and 28 Java-dependent signature/mTLS checks. Unchanged modules '
        'and log hashes support reusing the existing 49 Node checks. Target is restored to the Java 21 JAR.',
        'Two workers, six server JVMs and build/runtime coordinators have exited. Shared host, offline '
        'reviewer, normal restart and controlled file substitutions; no human, physical power-loss, '
        'isolated performance or real organization identity acceptance. Real settlement stays disabled. '
        'The previously frozen P11 runs are complete; no new performance claim is attached to this JAR.',
        'Directory checks cover owned components from plugin data downwards. They do not assert '
        'protection for arbitrary ancestors above plugin data or every concurrent TOCTOU replacement.'
    ],
    'owned_coordinators_confirmed_exited': [builds['worker_pid'], state['worker_pid']]
}
for jdk, digest in expected.items():
    prefix = f'review-storage-paths-java{jdk}-20261125'
    row = json.loads((work / (prefix + '.json')).read_text())
    assert row['plugin_sha256'] == digest == sha(work / f'review-storage-paths-java{jdk}.jar')
    assert row['counts'] == dict(tests=740, failures=0, errors=0, skipped=0) and row['signing_checks'] == 28
    summary['builds'][str(jdk)] = row
    for suffix in ['.json', '-verify.log', '-signing.log']: copy(work / (prefix + suffix), f'java{jdk}{suffix}')
assert sha(root / 'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar') == expected[21]
assert len(state['runs']) == 2 and state['plugin_sha256'] == expected[21]
for run in state['runs']:
    assert run['passed'] and run['exit_code'] == 0 and run['checks'] == 208
    kind = run['kind']; directory = work / f'review-storage-paths-runtime-{kind}-20261125'
    raw = json.loads(directory.with_suffix('.json').read_text())
    assert raw['passed'] and not raw.get('error') and not raw.get('cleanup_error')
    assert all(raw['checks'].values()) and raw['plugin_sha256'] == expected[21]
    assert len(raw['restarts']) == 3 and all(r['exit_code'] == 0 and r['ready'] for r in raw['restarts'])
    pids = [run['worker_pid']] + [r['pid'] for r in raw['restarts']]
    assert all(not Path('/proc', str(pid)).exists() for pid in pids)
    independent = work / f'review-storage-paths-{kind}-independent-review-20261125.json'
    decoded = json.loads(independent.read_text())
    assert decoded['path_snapshot_count'] == 152 and decoded['path_fault_count'] == 18
    assert len(decoded['signed_decisions']) == 8 and len(decoded['signed_artifacts']) == 7
    summary['runtime'].append({'kind': kind, 'passed': True, 'checks': 208,
        'owned_pids_confirmed_exited': pids, 'independent_review': decoded})
    copy(independent, kind + '/independent-review.json')
    copy(directory.with_suffix('.json'), kind + '/result.json')
    copy(work / (directory.name + '-launch.log'), kind + '/launch.log')
    for name in ['server.log', 'commands.log']: copy(directory / name, kind + '/' + name)
    for subpath in ['fixtures', 'plugins/StarGenesis/design-trust', 'plugins/StarGenesis/arena-review-trust',
                    'plugins/StarGenesis/arena-reviews', 'plugins/StarGenesis/published-designs']:
        for path in (directory / subpath).rglob('*'):
            if path.is_file(): copy(path, kind + '/' + str(path.relative_to(directory)))
    config = directory / 'plugins/StarGenesis/config.yml'
    assert 'allow-real-settlement: false' in config.read_text()
    copy(config, kind + '/plugins/StarGenesis/config.yml')
for name in ['review-storage-paths-build-sequence-20261125.json',
             'review-storage-paths-runtime-sequence-20261125.json', 'verify_review_storage_paths_20261125.py',
             'run_review_storage_paths_runtime_20261125.py', 'archive_review_storage_paths_20261125.py']:
    copy(work / name, name)
copy(work / 'review_review_storage_paths_20261125.py', 'independent-review.py')
copy(work / 'audit_review_storage_paths_20261125.py', 'portable-auditor.py')
for name in ['ReviewStoragePathsProbe.java', 'before.log', 'after.log', 'observation.json']:
    copy(work / 'review-storage-paths-probe-20261125' / name,
         'probe/' + {'before.log':'before-probe.log','after.log':'after-probe.log'}.get(name,name))
copy(work / 'trust-storage-access-node-20261125.log', 'probe/node-tests.log')
copy(work / 'review-storage-paths-node-reuse-20261125.json', 'node-reuse.json')
for source, target in [('targeted-20261125', 'targeted-java21'), ('boundaries-20261125', 'boundaries')]:
    copy(work / ('review-storage-paths-' + source + '.log'), 'probe/' + target + '.log')
sources = set(builds['source_sha256']) | set(state['source_sha256']) | {
    'stargenesis-paper/src/main/java/dev/stargenesis/paper/BoundedFileReader.java',
    'stargenesis-paper/src/main/java/dev/stargenesis/paper/PublishedDesignStore.java',
    'stargenesis-paper/src/test/java/dev/stargenesis/paper/ReviewStorageAccessTest.java',
    'stargenesis-paper/src/test/java/dev/stargenesis/paper/ArenaReviewQueueTest.java',
    'stargenesis-paper/src/test/java/dev/stargenesis/paper/ArenaReviewCommandsTest.java',
    'stargenesis-design/src/main/java/dev/stargenesis/design/DesignExchange.java',
    'stargenesis-design/src/main/java/dev/stargenesis/design/ArenaReviewSignature.java'}
for name in sorted(sources):
    assert subprocess.check_output(['git', 'show', '911a312:' + name], cwd=root) == (root / name).read_bytes()
    if name in builds['source_sha256']: assert sha(root / name) == builds['source_sha256'][name]
    if name in state['source_sha256']: assert sha(root / name) == state['source_sha256'][name]
    copy(root / name, 'source/' + name)
assert len({target for _,target,_ in copies}) == len(copies)
for source, target, digest in copies:
    assert sha(source) == digest
    target.parent.mkdir(parents=True, exist_ok=True); shutil.copy2(source, target)
source = 'stargenesis-paper/src/main/java/dev/stargenesis/paper/ArenaReviewQueue.java'
target = out / 'probe/before-source/ArenaReviewQueue.java'; target.parent.mkdir(parents=True, exist_ok=True)
target.write_bytes(subprocess.check_output(['git', 'show', 'fb549cd:' + source], cwd=root))
summary['files'] = {str(path.relative_to(out)): sha(path) for path in sorted(out.rglob('*')) if path.is_file()}
(out / 'manifest.json').write_text(json.dumps(summary['files'], indent=2) + '\n')
out.with_suffix('.json').write_text(json.dumps(summary, indent=2) + '\n')
print(json.dumps({'summary': str(out.with_suffix('.json')), 'files': len(summary['files'])}))
