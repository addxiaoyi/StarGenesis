from pathlib import Path
import datetime
import hashlib
import importlib.util
import json
import shutil
import subprocess
import sys
sys.dont_write_bytecode = True
root = Path('/home/add/stargenesis'); work = root / '.work'
out = root / 'docs/evidence/p8/storage-access-20261125'
assert not out.exists() and not out.with_suffix('.json').exists()
sha = lambda path: hashlib.sha256(Path(path).read_bytes()).hexdigest()
expected = {21: '5dc0597e568842941be469e2c621bc0589636f34a1649789b96743b07070371f',
            25: '52a93125f4cb9909d6764a2dc97ed86b5fdd9d2d0f79c99b97274cb703b1c148'}


def load(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec); spec.loader.exec_module(module); return module


def gone(pids):
    assert all(not Path('/proc', str(pid)).exists() for pid in pids), pids
    return sorted(set(pids))


copies = []


def copy(source, relative):
    source = Path(source); assert source.is_file(), source
    copies.append((source, out / relative, sha(source)))


builds = json.loads((work / 'arena-storage-access-build-sequence-20261125.json').read_text())
state = json.loads((work / 'arena-storage-access-runtime-retry-sequence-20261125.json').read_text())
initial_state = json.loads((work / 'arena-storage-access-runtime-sequence-20261125.json').read_text())
assert builds['lifecycle'] == state['lifecycle'] == 'completed' and builds['passed'] and state['passed']
assert initial_state['lifecycle'] == 'failed' and not initial_state['passed']
gone([builds['worker_pid'], state['worker_pid'], initial_state['worker_pid']])
for name, digest in builds['source_sha256'].items():
    assert hashlib.sha256(subprocess.check_output(['git', 'show', 'b5b3dd1:' + name], cwd=root)).hexdigest() == digest
for name, digest in state['source_sha256'].items(): assert sha(root / name) == digest
reviewer = load('arena_storage_review', work / 'review_arena_storage_access_20261125.py')
summary = {'phase': 'P8 inaccessible local room restoration and record substitution',
           'created_at': datetime.datetime.now(datetime.timezone.utc).isoformat(),
           'implementation_commit': 'b5b3dd1', 'harness_correction_commit': '3f83598', 'base_commit': '42767e2',
           'new_tests': 12, 'targeted_tests': 51, 'node_tests': 49, 'builds': {}, 'runtime': [],
           'scope': [
               'Old protocol-storage JAR returns an empty room list under POSIX parent-directory search denial, '
               'which satisfies the local gateway guard despite an existing room. Original bytes remain intact. '
               'This is a direct storage/policy probe, not observed migration or production data loss.',
               'Only ArenaRoomStore differs in the new JAR. Initial metadata absence is checked; reads are bounded '
               'and listed disappearance is an error. Save/delete reject non-regular record destinations, including links. '
               'Room format, live cached-room semantics and cluster ownership implementation are unchanged.',
               'Twelve new local tests cover parent/room-directory/file faults, gateway guard, exact partial-turn '
               'restoration, readable/dangling links, invalid sizes, path identity and first creation.',
               'Paper/Folia runtime each uses five offline clients, two faulty startups with directory/file access '
               'denial, repaired lobbies, and live readable/dangling record links rejecting start/delete. '
               'The parent-directory guard regression is not a server-startup test; earlier plugin services also use that directory.',
               'Existing local admission, failed start/action/final-turn/delete writes, repeated timeout failure, '
               'three owned-JVM crashes per server, exact recovery and stale-tick rejection also run. No clustered server regression is claimed.',
               'Initial Paper run failed because the test required a started-room action-count field in a lobby reply. '
               'The exact failure script/logs and three normal exits are retained. A harness-only correction matches '
               'tick 0/revision 4/pending-none and retains exact hash checks; the same frozen JAR passes the full rerun.',
               'Independent Python decoding checks all saved room bytes, checksums, roster, revisions and pending actions, '
               'then recomputes arena/1 state hashes for the fixed two-turn scenario. Both servers agree except room UUID.',
               'Shared-host builds, probes and runtime checks overlap frozen protocol-task P11 measurements. '
               'No performance result for this artifact, real settlement, humans or physical power-loss acceptance. '
               'JARs, mutable server configs and worlds are excluded.'
           ]}
for jdk, digest in expected.items():
    prefix = f'arena-storage-access-java{jdk}-20261125'
    data = json.loads((work / f'{prefix}.json').read_text())
    assert data['counts'] == dict(tests=550, failures=0, errors=0, skipped=0)
    assert data['plugin_sha256'] == digest == sha(work / f'arena-storage-access-java{jdk}.jar')
    assert data['changed_entries'] == ['dev/stargenesis/paper/ArenaRoomStore.class']
    assert data['signing_checks'] == 28 and data['signing_exit_code'] == 0
    summary['builds'][str(jdk)] = data
    for suffix in ['.json', '-verify.log', '-signing.log']: copy(work / f'{prefix}{suffix}', f'java{jdk}{suffix}')
assert sha(root / 'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar') == expected[21]
assert len(state['runs']) == 2 and state['plugin_sha256'] == expected[21]
for run in state['runs']:
    assert run['passed'] and run['exit_code'] == 0 and run['checks'] == 64
    kind, command = run['kind'], run['command']
    directory = Path(command[command.index('--directory') + 1]); result_path = Path(command[command.index('--result') + 1])
    raw = json.loads(result_path.read_text())
    assert raw['passed'] and not raw.get('error') and not raw.get('cleanup_error') and all(raw['checks'].values())
    assert raw['plugin_sha256'] == expected[21] and raw['script_sha256'] == sha(root / 'scripts/arena_match_recovery_smoke.mjs')
    for name, digest in raw['admission_fixture']['sources'].items():
        assert digest == sha(root / 'scripts/fixtures/arena-input' / name)
    assert sha(directory / 'plugins/SgArenaInputFixture.jar') == raw['admission_fixture']['jar_sha256']
    assert len(raw['lifecycles']) == 8 and sum(p['signal'] == 'SIGKILL' for p in raw['lifecycles']) == 3
    assert sum(p['exit_code'] == 0 for p in raw['lifecycles']) == 5
    pids = [run['worker_pid']] + [p['pid'] for p in raw['lifecycles']]
    assert 'allow-real-settlement: false' in (directory / 'plugins/StarGenesis/config.yml').read_text()
    assert not list((directory / 'plugins/StarGenesis/arena-matches').glob('*.match'))
    decoded = reviewer.review(directory, raw)
    summary['runtime'].append({'kind': kind, 'passed': True, 'checks': len(raw['checks']),
                               'owned_pids_confirmed_exited': gone(pids), 'independent_review': decoded})
    path = work / f'arena-storage-access-{kind}-independent-review-20261125.json'
    path.write_text(json.dumps(decoded, indent=2) + '\n'); copy(path, kind + '/independent-review.json')
    copy(result_path, kind + '/result.json'); copy(work / f'{directory.name}-launch.log', kind + '/launch.log')
    for path in directory.glob('*.log'): copy(path, kind + '/' + path.name)
    for path in (directory / 'room-checkpoints').glob('*.match'): copy(path, kind + '/room-checkpoints/' + path.name)
initial_directory = work / 'arena-storage-access-runtime-paper-20261125'
initial = json.loads(initial_directory.with_suffix('.json').read_text())
assert not initial['passed'] and initial['plugin_sha256'] == expected[21]
assert len(initial['lifecycles']) == 3 and all(p['exit_code'] == 0 for p in initial['lifecycles'])
summary['initial_failure'] = {'owned_pids_confirmed_exited': gone([initial_state['runs'][0]['worker_pid']] + [p['pid'] for p in initial['lifecycles']]),
                             'error': initial['error'], 'production_jar_unchanged': True}
copy(initial_directory.with_suffix('.json'), 'initial-runtime/result.json')
copy(work / 'arena-storage-access-runtime-paper-20261125-launch.log', 'initial-runtime/launch.log')
for path in initial_directory.glob('*.log'): copy(path, 'initial-runtime/' + path.name)
for path in (initial_directory / 'room-checkpoints').glob('*.match'): copy(path, 'initial-runtime/room-checkpoints/' + path.name)
for path in (work / 'arena-storage-access-initial-runtime-20261125').rglob('*'):
    if path.is_file(): copy(path, 'initial-runtime/' + str(path.relative_to(work / 'arena-storage-access-initial-runtime-20261125')))
queue = json.loads((work / 'p11-protocol-tasks-sequence-20261125.json').read_text())
pid = queue['worker_pid']; proc = Path('/proc', str(pid), 'stat')
identity = proc.exists() and int(proc.read_text().split()[21]) == 254344719
assert identity and queue['lifecycle'] == 'running'
for name, digest in queue['frozen_tools'].items(): assert sha(name) == digest
assert sha(work / 'p11-protocol-tasks-java21.jar') == queue['plugin_sha256']
overlap = {'recorded_at': datetime.datetime.now(datetime.timezone.utc).isoformat(), 'build_sequence': builds,
           'initial_runtime_sequence': initial_state, 'runtime_sequence': state, 'performance_queue_snapshot': queue,
           'performance_worker_identity_matches': identity,
           'note': 'Include arena storage builds, probes, initial failed harness run and successful retry in the '
                   'final frozen protocol-task P11 archive. A short local trust-store follow-up probe at 19:01 UTC also used this JAR; its observation is in .work/trust-storage-access-probe-20261125/observation.json. No performance result for this new JAR.'}
path = work / 'p11-protocol-tasks-overlap-arena-storage-access-20261125.json'
assert not path.exists(); path.write_text(json.dumps(overlap, indent=2) + '\n'); copy(path, 'overlap.json')
for name in ['arena-storage-access-build-sequence-20261125.json', 'arena-storage-access-runtime-sequence-20261125.json',
             'arena-storage-access-runtime-retry-sequence-20261125.json', 'arena-storage-access-runtime-launch-20261125.json',
             'arena-storage-access-runtime-retry-launch-20261125.json', 'verify_arena_storage_access_20261125.py',
             'run_arena_storage_access_runtime_20261125.py', 'run_arena_storage_access_runtime_retry_20261125.py',
             'archive_arena_storage_access_20261125.py']:
    copy(work / name, name)
copy(work / 'review_arena_storage_access_20261125.py', 'independent-review.py')
copy(work / 'audit_arena_storage_access_20261125.py', 'portable-auditor.py')
for name in ['ArenaStorageAccessProbe.java', 'before-probe.log', 'after-probe.log', 'targeted-java21.log', 'node-tests.log', 'boundaries.log']:
    copy(work / 'arena-storage-access-20261125' / name, 'probe/' + name)
sources = set(builds['source_sha256']) | set(state['source_sha256']) | {
    'stargenesis-paper/src/main/java/dev/stargenesis/paper/' + name + '.java'
    for name in ['BoundedFileReader', 'ArenaMatchService', 'ArenaRoom', 'ArenaRoomCheckpointCodec', 'ArenaNetworkPolicy']}
sources |= {'stargenesis-sim/src/main/java/dev/stargenesis/sim/ArenaMatchWorld.java',
            'stargenesis-design/src/main/resources/examples/arena_ruleset-v2.json'}
for name in sorted(sources):
    assert subprocess.check_output(['git', 'show', '3f83598:' + name], cwd=root) == (root / name).read_bytes()
    copy(root / name, 'source/' + name)
for source, target, digest in copies:
    assert sha(source) == digest
    target.parent.mkdir(parents=True, exist_ok=True); shutil.copy2(source, target)
summary['files'] = {str(path.relative_to(out)): sha(path) for path in sorted(out.rglob('*')) if path.is_file()}
(out / 'manifest.json').write_text(json.dumps(summary['files'], indent=2) + '\n')
out.with_suffix('.json').write_text(json.dumps(summary, indent=2) + '\n')
auditor = load('arena_storage_portable', work / 'audit_arena_storage_access_20261125.py')
summary['portable_audit'] = auditor.audit(out.with_suffix('.json'))
out.with_suffix('.json').write_text(json.dumps(summary, indent=2) + '\n')
print(json.dumps(summary['portable_audit']))
