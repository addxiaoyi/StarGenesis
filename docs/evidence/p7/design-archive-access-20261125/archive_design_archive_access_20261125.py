from pathlib import Path
import datetime
import hashlib
import json
import shutil
import subprocess
import sys
import cryptography

root = Path('/home/add/stargenesis'); work = root / '.work'
out = root / 'docs/evidence/p7/design-archive-access-20261125'
assert not out.exists() and not out.with_suffix('.json').exists()
sha = lambda path: hashlib.sha256(Path(path).read_bytes()).hexdigest()
expected = {21: '8589df10c0b970e75ae089255ff3ef36926293d37961157daba9627538e7f5c6',
            25: '299ec2ec8335ec5bb21883e927b81893871a73cc20c195a4f7084d6235a315a6'}
builds = json.loads((work / 'design-archive-access-build-sequence-20261125.json').read_text())
state = json.loads((work / 'design-archive-access-runtime-sequence-20261125.json').read_text())
for record in [builds, state]:
    assert record['passed'] and record['lifecycle'] == 'completed'
    assert not Path('/proc', str(record['worker_pid'])).exists()
copies = []


def copy(source, destination):
    source = Path(source); assert source.is_file(), source
    copies.append((source, out / destination, sha(source)))


summary = {
    'phase': 'P7/P10 signed archive access and trust revocation',
    'created_at': datetime.datetime.now(datetime.timezone.utc).isoformat(),
    'base_commit': 'cfc6207', 'implementation_commit': 'e87b297',
    'new_tests': 12, 'targeted_tests': 37, 'node_tests': 49, 'builds': {}, 'runtime': [],
    'independent_crypto': {'library': 'Python cryptography', 'version': cryptography.__version__},
    'scope': [
        'The old published-storage JAR falsely returned an empty archive or missing package under parent '
        'traversal denial; exact lookup also followed an archive directory link. Local temporary fixtures '
        'preserved their original bytes. No untrusted import or external exploit was observed.',
        'SignedDesignArchiveStore uses checked absence in import/list/find and validates the archive '
        'directory before exact lookup. Directory listing caps entries before sorting; existing bounded '
        'NOFOLLOW package reads and current-publisher trust requirements remain enforced.',
        'Twelve new tests cover directory and record permission faults, readable/dangling directory and '
        'record links, wrong path types, invalid sizes, trust revocation and first import. Only '
        'SignedDesignArchiveStore and its nested ImportedDesign class differ in the new JAR.',
        'Paper/Folia each pass 36 console checks: first/duplicate import, access and link failures, wrong '
        'artifact filename, damaged package, exact restoration, trust revocation and normal restart. '
        'Each uses a generated in-memory Ed25519 private key that is never written to disk.',
        'Independent Python cryptography review verifies eight package copies, canonical blueprint '
        'bytes/content hashes, artifact hashes and signatures, and confirms persisted publisher revocation.',
        'The 49 unchanged Node checks reuse their passing log with exact source/module hashes. '
        'Full Java verify and 28 Java-dependent signing/mTLS checks rerun on each JDK.',
        'Shared host, no player clients, four normal server exits, real settlement disabled. No human, '
        'physical power-loss or performance acceptance. The older frozen P11 queue continues unchanged.'
    ],
    'owned_coordinators_confirmed_exited': [builds['worker_pid'], state['worker_pid']]
}
for jdk, digest in expected.items():
    prefix = f'design-archive-access-java{jdk}-20261125'
    row = json.loads((work / (prefix + '.json')).read_text())
    assert row['plugin_sha256'] == digest == sha(work / f'design-archive-access-java{jdk}.jar')
    assert row['counts'] == dict(tests=616, failures=0, errors=0, skipped=0) and row['signing_checks'] == 28
    summary['builds'][str(jdk)] = row
    for suffix in ['.json', '-verify.log', '-signing.log']: copy(work / (prefix + suffix), f'java{jdk}{suffix}')
assert sha(root / 'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar') == expected[21]
assert len(state['runs']) == 2 and state['plugin_sha256'] == expected[21]
for run in state['runs']:
    assert run['passed'] and run['exit_code'] == 0 and run['checks'] == 36
    kind = run['kind']; directory = work / f'design-archive-access-runtime-{kind}-20261125'
    raw = json.loads(directory.with_suffix('.json').read_text())
    assert raw['passed'] and not raw.get('error') and not raw.get('cleanup_error')
    assert all(raw['checks'].values()) and raw['plugin_sha256'] == expected[21]
    assert len(raw['lifecycles']) == 2 and all(r['exit_code'] == 0 and r['ready'] for r in raw['lifecycles'])
    pids = [run['worker_pid']] + [r['pid'] for r in raw['lifecycles']]
    assert all(not Path('/proc', str(pid)).exists() for pid in pids)
    independent = work / f'design-archive-access-{kind}-independent-review-20261125.json'
    summary['runtime'].append({'kind': kind, 'passed': True, 'checks': 36,
        'owned_pids_confirmed_exited': pids, 'independent_review': json.loads(independent.read_text())})
    copy(independent, kind + '/independent-review.json')
    copy(directory.with_suffix('.json'), kind + '/result.json')
    copy(work / (directory.name + '-launch.log'), kind + '/launch.log')
    for name in ['server.log', 'commands.log']: copy(directory / name, kind + '/' + name)
    copy(directory / 'plugins/StarGenesis/config.yml', kind + '/plugins/StarGenesis/config.yml')
    for subpath in ['fixtures', 'plugins/StarGenesis/design-library', 'plugins/StarGenesis/design-trust']:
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
           'note': 'Include the signed archive builds, local probes and Paper/Folia runtime in the final '
                   'frozen protocol-task P11 archive. No new long benchmark was launched.'}
overlap_path = work / 'p11-protocol-tasks-overlap-design-archive-access-20261125.json'
if overlap_path.exists():
    recorded = json.loads(overlap_path.read_text()); assert recorded['final_build'] == builds and recorded['runtime'] == state
else:
    overlap_path.write_text(json.dumps(overlap, indent=2) + '\n')
copy(overlap_path, 'overlap.json')
for name in ['design-archive-access-build-sequence-20261125.json',
             'design-archive-access-runtime-sequence-20261125.json', 'verify_design_archive_access_20261125.py', 'run_design_archive_access_runtime_20261125.py',
             'archive_design_archive_access_20261125.py']:
    copy(work / name, name)
copy(work / 'review_design_archive_access_20261125.py', 'independent-review.py')
copy(work / 'audit_design_archive_access_20261125.py', 'portable-auditor.py')
for name in ['DesignArchiveAccessProbe.java', 'before-probe.log', 'after-probe.log', 'observation.json']:
    copy(work / 'design-archive-access-probe-20261125' / name, 'probe/' + name)
copy(work / 'trust-storage-access-node-20261125.log', 'probe/node-tests.log')
copy(work / 'design-archive-access-node-reuse-20261125.json', 'node-reuse.json')
for source, target in [('targeted-20261125', 'targeted-java21'),
                        ('boundaries-20261125', 'boundaries')]:
    copy(work / ('design-archive-access-' + source + '.log'), 'probe/' + target + '.log')
reuse = json.loads((work / 'design-archive-access-node-reuse-20261125.json').read_text())
sources = set(builds['source_sha256']) | set(state['source_sha256']) | set(reuse['files']) | {
    'stargenesis-paper/src/main/java/dev/stargenesis/paper/BoundedFileReader.java',
    'stargenesis-design/src/main/java/dev/stargenesis/design/DesignExchange.java',
    'stargenesis-design/src/main/java/dev/stargenesis/design/SignedDesignArtifact.java'}
for name in sorted(sources):
    assert subprocess.check_output(['git', 'show', 'e87b297:' + name], cwd=root) == (root / name).read_bytes()
    if name in builds['source_sha256']: assert sha(root / name) == builds['source_sha256'][name]
    if name in state['source_sha256']: assert sha(root / name) == state['source_sha256'][name]
    copy(root / name, 'source/' + name)
for source, target, digest in copies:
    assert sha(source) == digest
    target.parent.mkdir(parents=True, exist_ok=True); shutil.copy2(source, target)
for name in ['SignedDesignArchiveStore']:
    source = 'stargenesis-paper/src/main/java/dev/stargenesis/paper/' + name + '.java'
    target = out / 'probe/before-source' / (name + '.java'); target.parent.mkdir(parents=True, exist_ok=True)
    target.write_bytes(subprocess.check_output(['git', 'show', 'cfc6207:' + source], cwd=root))
summary['files'] = {str(path.relative_to(out)): sha(path) for path in sorted(out.rglob('*')) if path.is_file()}
(out / 'manifest.json').write_text(json.dumps(summary['files'], indent=2) + '\n')
out.with_suffix('.json').write_text(json.dumps(summary, indent=2) + '\n')
print(json.dumps({'summary': str(out.with_suffix('.json')), 'files': len(summary['files'])}))
