from pathlib import Path
import datetime
import hashlib
import json
import shutil
import subprocess
import sys

root = Path('/home/add/stargenesis'); work = root / '.work'
out = root / 'docs/evidence/p5/ecology-storage-access-20261125'
assert not out.exists() and not out.with_suffix('.json').exists()
sha = lambda path: hashlib.sha256(Path(path).read_bytes()).hexdigest()
expected = {21: '9c44668a6dc4eb75047a819ff66e41263772cf49b4eca4b09a13ef0cac459543',
            25: 'd7f844e3c157cce1c00ab4ca36472a3b748c34535a8edf0b9ecd9987d50eb7cc'}
builds = json.loads((work / 'ecology-storage-access-build-sequence-20261125.json').read_text())
state = json.loads((work / 'ecology-storage-access-runtime-sequence-20261125.json').read_text())
for record in [builds, state]:
    assert record['passed'] and record['lifecycle'] == 'completed'
    assert not Path('/proc', str(record['worker_pid'])).exists()
copies = []


def copy(source, destination):
    source = Path(source); assert source.is_file(), source
    copies.append((source, out / destination, sha(source)))


summary = {
    'phase': 'P5 shared ecology storage access, cached state and restart/crash recovery',
    'created_at': datetime.datetime.now(datetime.timezone.utc).isoformat(),
    'base_commit': 'edc442c', 'implementation_commit': '7fc7eac',
    'new_tests': 18, 'targeted_tests': 43, 'node_tests': 49, 'builds': {}, 'runtime': [],
    'independent_review': 'Python standard-library binary decoding, SHA-256 state hash and conservation validation',
    'scope': [
        'The previous signed-archive JAR replaces a linked ecology record on save and follows a linked '
        'group directory on direct lookup/delete; deletion removes the target record. Reproduced only '
        'with local temporary groups, restored and cleaned afterward. No unrelated or real-player data touched.',
        'EcologyGroupStore validates its directory before lookup/delete and rejects non-regular save '
        'targets. Checked absence, bounded NOFOLLOW reads and checked read/list exceptions preserve '
        'startup failure and stop cached state or roster changes when a commit fails.',
        'Eighteen new tests cover traversal permissions, unreadable files, directory/record links, '
        'wrong types, invalid sizes, corruption, identity paths, first save and cached command state. '
        'Only EcologyGroupStore changes in the new plugin JAR.',
        'Paper/Folia each pass 76 checks: 19 storage checks plus 57 existing admission/commit/recovery '
        'checks. Four live link faults reject step/roster/delete; six permission/link startup faults '
        'reject plugin enable. Repair preserves exact bytes and permits normal retries.',
        'Each server retains 180 seconds of denied writes, stale menu/command checks, 2000 mixed '
        'admission requests, four owned JVM crashes, eight normal JVM exits and three offline players. '
        'Across both servers, independent review decodes 20 checkpoints, recomputes ecology/4 state hashes, validates '
        'group/owner/member identity, habitat sums and matter/energy conservation.',
        'The 49 unchanged Node tests reuse their prior log with exact source/module hashes. Full Java '
        'verify and 28 Java-dependent signing/mTLS checks rerun on both JDKs.',
        'Shared host, no real settlement. Offline clients and process termination do not provide human, '
        'physical power-loss or performance acceptance. Folia overlaps the arena directory deletion regression; '
        'the older frozen P11 queue remains unchanged.'
    ],
    'owned_coordinators_confirmed_exited': [builds['worker_pid'], state['worker_pid']]
}
for jdk, digest in expected.items():
    prefix = f'ecology-storage-access-java{jdk}-20261125'
    row = json.loads((work / (prefix + '.json')).read_text())
    assert row['plugin_sha256'] == digest == sha(work / f'ecology-storage-access-java{jdk}.jar')
    assert row['counts'] == dict(tests=634, failures=0, errors=0, skipped=0) and row['signing_checks'] == 28
    summary['builds'][str(jdk)] = row
    for suffix in ['.json', '-verify.log', '-signing.log']: copy(work / (prefix + suffix), f'java{jdk}{suffix}')
# Runtime pins the immutable ecology JAR; later independent builds may update target.
assert state['plugin_sha256'] == expected[21]
assert len(state['runs']) == 2 and state['plugin_sha256'] == expected[21]
for run in state['runs']:
    assert run['passed'] and run['exit_code'] == 0 and run['checks'] == 76
    kind = run['kind']; directory = work / f'ecology-storage-access-runtime-{kind}-20261125'
    raw = json.loads(directory.with_suffix('.json').read_text())
    assert raw['passed'] and not raw.get('error') and not raw.get('cleanup_error')
    assert all(raw['checks'].values()) and raw['plugin_sha256'] == expected[21]
    assert len(raw['lifecycles']) == 12
    assert sum(r['signal'] == 'SIGKILL' for r in raw['lifecycles']) == 4
    assert sum(r['exit_code'] == 0 for r in raw['lifecycles']) == 8
    assert sum(bool(r.get('plugin_rejected')) for r in raw['lifecycles']) == 6
    pids = [run['worker_pid']] + [r['pid'] for r in raw['lifecycles']]
    assert all(not Path('/proc', str(pid)).exists() for pid in pids)
    independent = work / f'ecology-storage-access-{kind}-independent-review-20261125.json'
    summary['runtime'].append({'kind': kind, 'passed': True, 'checks': 76,
        'owned_pids_confirmed_exited': pids, 'independent_review': json.loads(independent.read_text())})
    copy(independent, kind + '/independent-review.json')
    copy(directory.with_suffix('.json'), kind + '/result.json')
    copy(work / (directory.name + '-launch.log'), kind + '/launch.log')
    for name in ['server.log', 'commands.log']: copy(directory / name, kind + '/' + name)
    copy(directory / 'plugins/StarGenesis/config.yml', kind + '/plugins/StarGenesis/config.yml')
    for subpath in ['checkpoints', 'plugins/StarGenesis/ecology-groups']:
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
           'note': 'Include the ecology storage builds, local probes and Paper/Folia runtime in the final '
                   'frozen protocol-task P11 archive. No new long benchmark was launched.'}
overlap_path = work / 'p11-protocol-tasks-overlap-ecology-storage-access-20261125.json'
if overlap_path.exists():
    recorded = json.loads(overlap_path.read_text()); assert recorded['final_build'] == builds and recorded['runtime'] == state
else:
    overlap_path.write_text(json.dumps(overlap, indent=2) + '\n')
copy(overlap_path, 'overlap.json')
for name in ['ecology-storage-access-build-sequence-20261125.json',
             'ecology-storage-access-runtime-sequence-20261125.json', 'verify_ecology_storage_access_20261125.py', 'run_ecology_storage_access_runtime_20261125.py',
             'archive_ecology_storage_access_20261125.py']:
    copy(work / name, name)
copy(work / 'review_ecology_storage_access_20261125.py', 'independent-review.py')
copy(work / 'audit_ecology_storage_access_20261125.py', 'portable-auditor.py')
copy(work / 'ecology-storage-access-auditor-validation-20261125.json', 'auditor-validation.json')
for name in ['EcologyStorageAccessProbe.java', 'before-probe.log', 'after-probe.log', 'observation.json']:
    copy(work / 'ecology-storage-access-probe-20261125' / name, 'probe/' + name)
copy(work / 'trust-storage-access-node-20261125.log', 'probe/node-tests.log')
copy(work / 'ecology-storage-access-node-reuse-20261125.json', 'node-reuse.json')
for source, target in [('targeted-20261125', 'targeted-java21'),
                        ('boundaries-20261125', 'boundaries')]:
    copy(work / ('ecology-storage-access-' + source + '.log'), 'probe/' + target + '.log')
reuse = json.loads((work / 'ecology-storage-access-node-reuse-20261125.json').read_text())
sources = set(builds['source_sha256']) | set(state['source_sha256']) | set(reuse['files']) | {
    'stargenesis-paper/src/main/java/dev/stargenesis/paper/BoundedFileReader.java',
    'stargenesis-paper/src/main/java/dev/stargenesis/paper/SharedEcologyCommands.java',
    'stargenesis-paper/src/main/java/dev/stargenesis/paper/EcologyGroupCodec.java',
    'stargenesis-paper/src/main/java/dev/stargenesis/paper/EcologyGroupRecord.java',
    'stargenesis-paper/src/main/java/dev/stargenesis/paper/EcologySession.java',
    'stargenesis-sim/src/main/java/dev/stargenesis/sim/EcologyCheckpointCodec.java',
    'stargenesis-sim/src/main/java/dev/stargenesis/sim/EcologyWorld.java'}
for name in sorted(sources):
    assert subprocess.check_output(['git', 'show', summary['implementation_commit'] + ':' + name], cwd=root) == (root / name).read_bytes()
    if name in builds['source_sha256']: assert sha(root / name) == builds['source_sha256'][name]
    if name in state['source_sha256']: assert sha(root / name) == state['source_sha256'][name]
    copy(root / name, 'source/' + name)
for source, target, digest in copies:
    assert sha(source) == digest
    target.parent.mkdir(parents=True, exist_ok=True); shutil.copy2(source, target)
for name in ['EcologyGroupStore']:
    source = 'stargenesis-paper/src/main/java/dev/stargenesis/paper/' + name + '.java'
    target = out / 'probe/before-source' / (name + '.java'); target.parent.mkdir(parents=True, exist_ok=True)
    target.write_bytes(subprocess.check_output(['git', 'show', 'edc442c:' + source], cwd=root))
summary['files'] = {str(path.relative_to(out)): sha(path) for path in sorted(out.rglob('*')) if path.is_file()}
(out / 'manifest.json').write_text(json.dumps(summary['files'], indent=2) + '\n')
out.with_suffix('.json').write_text(json.dumps(summary, indent=2) + '\n')
print(json.dumps({'summary': str(out.with_suffix('.json')), 'files': len(summary['files'])}))
