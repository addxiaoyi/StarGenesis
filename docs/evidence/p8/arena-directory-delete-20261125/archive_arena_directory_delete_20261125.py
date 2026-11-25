from pathlib import Path
import datetime
import hashlib
import json
import shutil
import subprocess
import sys

root = Path('/home/add/stargenesis'); work = root / '.work'
out = root / 'docs/evidence/p8/arena-directory-delete-20261125'
assert not out.exists() and not out.with_suffix('.json').exists()
sha = lambda path: hashlib.sha256(Path(path).read_bytes()).hexdigest()
expected = {jdk: json.loads((work / f'arena-directory-delete-java{jdk}-20261125.json').read_text())['plugin_sha256'] for jdk in [21,25]}
assert expected[21] == '65ca027ff14ede7018347005b051ee723a756078daa9eed040bbf53ec7c273a9'
builds = json.loads((work / 'arena-directory-delete-build-sequence-20261125.json').read_text())
state = json.loads((work / 'arena-directory-delete-runtime-sequence-20261125.json').read_text())
for record in [builds, state]:
    assert record['passed'] and record['lifecycle'] == 'completed'
    assert not Path('/proc', str(record['worker_pid'])).exists()
copies = []


def copy(source, destination):
    source = Path(source); assert source.is_file(), source
    copies.append((source, out / destination, sha(source)))


summary = {
    'phase': 'P8 linked room directory deletion refusal and cached room recovery',
    'created_at': datetime.datetime.now(datetime.timezone.utc).isoformat(),
    'base_commit': '7fc7eac', 'implementation_commit': '93b5547',
    'new_tests': 3, 'targeted_tests': 29, 'node_tests': 49, 'builds': {}, 'runtime': [],
    'independent_review': 'Python standard-library binary decoding and independent arena/1 state hash validation',
    'scope': [
        'A local temporary lobby probe on the preceding ecology JAR shows delete follows a linked '
        'arena-matches directory and removes the target record. The fixture was restored and removed; '
        'no unrelated or real-player data was touched.',
        'ArenaRoomStore.delete validates explicit directory absence and real directory type before '
        'resolving a room record. Both readable and dangling directory links fail before deletion. '
        'Only ArenaRoomStore differs in the new plugin JAR; room/cluster formats are unchanged.',
        'Three new tests cover readable/dangling linked directories and a regular file in place of '
        'the directory. They verify existing and absent room IDs, preserved target bytes and repair.',
        'Paper/Folia each pass 68 checks: four new directory-link checks plus 64 storage/admission '
        'and commit-recovery checks. Host stop and lobby leave reject linked directories without '
        'losing the cached room; repair preserves the exact lobby.',
        'Each server uses five offline players, eight JVM lifecycles, three owned process crashes, '
        'failed writes/actions/turn timeouts, stale tick replay, and eventual deletion. Independent '
        'review decodes 24 room checkpoints, recomputes arena/1 hashes, and compares both servers '
        'apart from random room identity.',
        'The 49 unchanged Node checks reuse a passing log with exact source hashes; full verify '
        'and 28 Java-dependent signing/mTLS tests run on both JDKs.',
        'Shared host overlapping ecology regression and the older frozen protocol-task P11 queue. '
        'No real settlement, human, physical power-loss, cluster failover or performance acceptance.'
    ],
    'owned_coordinators_confirmed_exited': [builds['worker_pid'], state['worker_pid']]
}
for jdk, digest in expected.items():
    prefix = f'arena-directory-delete-java{jdk}-20261125'
    row = json.loads((work / (prefix + '.json')).read_text())
    assert row['plugin_sha256'] == digest == sha(work / f'arena-directory-delete-java{jdk}.jar')
    assert row['counts'] == dict(tests=637, failures=0, errors=0, skipped=0) and row['signing_checks'] == 28
    summary['builds'][str(jdk)] = row
    for suffix in ['.json', '-verify.log', '-signing.log']: copy(work / (prefix + suffix), f'java{jdk}{suffix}')
# Runtime pins the immutable arena JAR; later independent builds may update target.
assert state['plugin_sha256'] == expected[21]
assert len(state['runs']) == 2 and state['plugin_sha256'] == expected[21]
for run in state['runs']:
    assert run['passed'] and run['exit_code'] == 0 and run['checks'] == 68
    kind = run['kind']; directory = work / f'arena-directory-delete-runtime-{kind}-20261125'
    raw = json.loads(directory.with_suffix('.json').read_text())
    assert raw['passed'] and not raw.get('error') and not raw.get('cleanup_error')
    assert all(raw['checks'].values()) and raw['plugin_sha256'] == expected[21]
    assert len(raw['lifecycles']) == 8
    assert sum(r['signal'] == 'SIGKILL' for r in raw['lifecycles']) == 3
    assert sum(r['exit_code'] == 0 for r in raw['lifecycles']) == 5
    assert all(r['ready'] for r in raw['lifecycles'])
    pids = [run['worker_pid']] + [r['pid'] for r in raw['lifecycles']]
    assert all(not Path('/proc', str(pid)).exists() for pid in pids)
    independent = work / f'arena-directory-delete-{kind}-independent-review-20261125.json'
    summary['runtime'].append({'kind': kind, 'passed': True, 'checks': 68,
        'owned_pids_confirmed_exited': pids, 'independent_review': json.loads(independent.read_text())})
    copy(independent, kind + '/independent-review.json')
    copy(directory.with_suffix('.json'), kind + '/result.json')
    copy(work / (directory.name + '-launch.log'), kind + '/launch.log')
    for name in ['server.log', 'commands.log']: copy(directory / name, kind + '/' + name)
    copy(directory / 'plugins/StarGenesis/config.yml', kind + '/plugins/StarGenesis/config.yml')
    for subpath in ['room-checkpoints', 'plugins/StarGenesis/arena-matches']:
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
           'note': 'Include the arena directory deletion builds, local probes and Paper/Folia runtime in the final '
                   'frozen protocol-task P11 archive. No new long benchmark was launched.'}
overlap_path = work / 'p11-protocol-tasks-overlap-arena-directory-delete-20261125.json'
if overlap_path.exists():
    recorded = json.loads(overlap_path.read_text()); assert recorded['final_build'] == builds and recorded['runtime'] == state
else:
    overlap_path.write_text(json.dumps(overlap, indent=2) + '\n')
copy(overlap_path, 'overlap.json')
for name in ['arena-directory-delete-build-sequence-20261125.json',
             'arena-directory-delete-runtime-sequence-20261125.json', 'verify_arena_directory_delete_20261125.py', 'run_arena_directory_delete_runtime_20261125.py',
             'archive_arena_directory_delete_20261125.py']:
    copy(work / name, name)
copy(work / 'review_arena_directory_delete_20261125.py', 'independent-review.py')
copy(work / 'audit_arena_directory_delete_20261125.py', 'portable-auditor.py')
for name in ['ArenaDirectoryDeleteProbe.java', 'before-probe.log', 'after-probe.log', 'observation.json']:
    copy(work / 'arena-directory-delete-probe-20261125' / name, 'probe/' + name)
copy(work / 'trust-storage-access-node-20261125.log', 'probe/node-tests.log')
copy(work / 'arena-directory-delete-node-reuse-20261125.json', 'node-reuse.json')
for source, target in [('targeted-20261125', 'targeted-java21'),
                        ('boundaries-20261125', 'boundaries')]:
    copy(work / ('arena-directory-delete-' + source + '.log'), 'probe/' + target + '.log')
reuse = json.loads((work / 'arena-directory-delete-node-reuse-20261125.json').read_text())
sources = set(builds['source_sha256']) | set(state['source_sha256']) | set(reuse['files']) | {
    'stargenesis-paper/src/main/java/dev/stargenesis/paper/BoundedFileReader.java',
    'stargenesis-paper/src/main/java/dev/stargenesis/paper/ArenaMatchService.java',
    'stargenesis-paper/src/main/java/dev/stargenesis/paper/ArenaRoomCheckpointCodec.java',
    'stargenesis-paper/src/main/java/dev/stargenesis/paper/ArenaRoom.java',
    'stargenesis-sim/src/main/java/dev/stargenesis/sim/ArenaMatchWorld.java'}
for name in sorted(sources):
    assert subprocess.check_output(['git', 'show', summary['implementation_commit'] + ':' + name], cwd=root) == (root / name).read_bytes()
    if name in builds['source_sha256']: assert sha(root / name) == builds['source_sha256'][name]
    if name in state['source_sha256']: assert sha(root / name) == state['source_sha256'][name]
    copy(root / name, 'source/' + name)
for source, target, digest in copies:
    assert sha(source) == digest
    target.parent.mkdir(parents=True, exist_ok=True); shutil.copy2(source, target)
for name in ['ArenaRoomStore']:
    source = 'stargenesis-paper/src/main/java/dev/stargenesis/paper/' + name + '.java'
    target = out / 'probe/before-source' / (name + '.java'); target.parent.mkdir(parents=True, exist_ok=True)
    target.write_bytes(subprocess.check_output(['git', 'show', '7fc7eac:' + source], cwd=root))
summary['files'] = {str(path.relative_to(out)): sha(path) for path in sorted(out.rglob('*')) if path.is_file()}
(out / 'manifest.json').write_text(json.dumps(summary['files'], indent=2) + '\n')
out.with_suffix('.json').write_text(json.dumps(summary, indent=2) + '\n')
print(json.dumps({'summary': str(out.with_suffix('.json')), 'files': len(summary['files'])}))
