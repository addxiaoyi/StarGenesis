from pathlib import Path
import base64, datetime, hashlib, importlib.util, json, re, shutil, subprocess

root = Path('/home/add/stargenesis'); work = root / '.work'
out = root / 'docs/evidence/p6/storage-access-20261125'
expected = {21: '4c3ed258e3eaf270fba54e0301ed4216535970b3404587dc4674d3ba7e92ec46',
            25: 'c99dfcad737cc9e0e2f3eeefa14404c8b9fa9e4517f28f1b5abe5c32c9926e5a'}
sha = lambda path: hashlib.sha256(Path(path).read_bytes()).hexdigest()
assert not out.exists() and not out.with_suffix('.json').exists()
copies = []


def copy(source, relative):
    source = Path(source); assert source.is_file(), source
    copies.append((source, out / relative, sha(source)))


def gone(pids):
    assert all(not Path('/proc', str(pid)).exists() for pid in pids), pids
    return pids


def load(name, file):
    spec = importlib.util.spec_from_file_location(name, file)
    module = importlib.util.module_from_spec(spec); spec.loader.exec_module(module)
    return module


factory_review = load('factory_review', work / 'protocol-tasks-factory-audit-20261125.py')
arena_review = load('arena_review', work / 'protocol-tasks-arena-audit-20261125.py')
portable_review = load('portable_review', work / 'audit_factory_storage_access_20261125.py')
build_path = work / 'factory-storage-access-build-sequence-20261125.json'
builds = json.loads(build_path.read_text())
assert builds['lifecycle'] == 'completed' and builds['passed']; gone([builds['worker_pid']])
for name, digest in builds['source_sha256'].items():
    path = root / name if name != 'scripts/protocol_proxy_smoke.mjs' else work / 'factory-storage-access-20261125/protocol_proxy_smoke-at-build.mjs'
    assert sha(path) == digest, name
summary = {
    'phase': 'P6 factory storage access failure and shared command outbox boundaries',
    'created_at': datetime.datetime.now(datetime.timezone.utc).isoformat(),
    'implementation_commit': 'b9c64ee', 'base_commit': '98c48c9',
    'plugin_sha256': expected[21], 'builds': {}, 'runtime': [],
    'targeted_java_tests': 48, 'new_storage_access_tests': 26, 'node_tests': 49,
    'before_plugin_sha256': 'eccf5e615a6f2a1a0289a1dfd985f058b96a05d396119a401c44b4a5ce70bc19',
    'scope': [
        'Old frozen JAR reproduces six false-absence reads under real POSIX search denial and loss of a prior receipt after access returns. '
        'The same probe against the new frozen JAR rejects all six reads and preserves the prior receipt.',
        'Five record types use checked metadata lookup, regular-file and final-component NOFOLLOW checks, descriptor size and bounded actual reads. '
        'Factory WAL preparation also propagates unknown/access-denied state. Formats and commit order are unchanged.',
        'New regression tests cover file/directory permissions, readable/dangling final symlinks, directories as records, startup refusal, '
        'recovery retaining earlier receipts, genuine first startup and growth/disappearance/symlink substitution after metadata lookup.',
        'Shared local host with owned Paper/Folia backends, Velocity, offline clients and local mTLS etcd. '
        'Frozen ec... protocol-task P11 measurements overlap the build/probe/runtime activity and are not measurements of this new JAR.',
        'Factory runtime tests preserve a prepared WAL through SIGKILL, reject startup while relay search permission is denied, '
        'then exercise receipt-write failure, exact recovery and queue/collection replay. Arena regressions exercise the shared outbox reader.',
        'Final factory bytes are compared against a fresh seven-command production-session replay and the pre-fix scenario result. '
        'The replay uses production codecs/session logic; Python separately checks original admitted packet signatures and receipt encodings.',
        'Runtime script received an optional-roster handling correction after Java builds; both build-time and executed scripts are archived. '
        'No production code or JAR changed after the builds. An extra replay-reviewer history-count assertion was corrected; its initial source is retained.',
        'HMAC secrets, private TLS keys, mutable worlds, etcd databases and JARs are excluded from the archive.',
        'No real settlement, human, physical power-loss, complete hostile-filesystem-race, isolated performance or target-hardware acceptance.'
    ]
}
assert sha(work / 'protocol-tasks-java21.jar') == summary['before_plugin_sha256']
for jdk, digest in expected.items():
    prefix = f'factory-storage-access-java{jdk}-20261125'
    data = json.loads((work / f'{prefix}.json').read_text())
    assert data['counts'] == dict(tests=518, failures=0, errors=0, skipped=0)
    assert data['plugin_sha256'] == digest == sha(work / f'factory-storage-access-java{jdk}.jar')
    assert data['signing_checks'] == 28 and data['signing_exit_code'] == 0
    summary['builds'][str(jdk)] = data
    for suffix in ['.json', '-verify.log', '-signing.log']: copy(work / f'{prefix}{suffix}', f'java{jdk}{suffix}')
assert sha(root / 'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar') == expected[21]
probe = work / 'factory-storage-access-20261125'
assert 'Tests run: 48, Failures: 0, Errors: 0, Skipped: 0' in (probe / 'targeted-java21.log').read_text()
assert '# tests 31\n' in (probe / 'node-tests.log').read_text()
assert '# tests 18\n' in (probe / 'node-design-tests.log').read_text()
for name in ['FactoryStorageAccessProbe.java', 'before-probe.log', 'after-probe.log',
             'FactoryStorageRuntimeReview.java', 'FactoryStorageRuntimeReview-initial.java', 'reviewer-correction.json',
             'targeted-java21.log', 'node-tests.log', 'node-design-tests.log', 'boundaries.log',
             'factory-independent-review.json', 'arena-paper-independent-review.json',
             'protocol_proxy_smoke-at-build.mjs']:
    copy(probe / name, 'probe/' + name)

state_path = work / 'factory-storage-access-runtime-sequence-20261125.json'
state = json.loads(state_path.read_text())
assert state['lifecycle'] == 'completed' and state['passed'] and len(state['runs']) == 4
assert state['plugin_sha256'] == expected[21]; gone([state['worker_pid']])
for name, digest in state['source_sha256'].items(): assert sha(root / name) == digest, name
for run in state['runs']:
    mode, kind = run['mode'], run['kind']; relative = mode + '-' + kind
    assert run['passed'] and run['exit_code'] == 0
    result_path = Path(run['command'][run['command'].index('--result') + 1])
    directory = Path(run['command'][run['command'].index('--directory') + 1])
    raw = json.loads(result_path.read_text())
    assert raw['passed'] and not raw.get('error') and all(raw['checks'].values())
    assert len(raw['checks']) == {'factory': 37, 'arena': 41}[mode]
    assert raw['plugin_jar_sha256'] == expected[21]
    assert sha(root / 'scripts/protocol_proxy_smoke.mjs') == raw['benchmark_script_sha256']
    for name, digest in raw['admission_fixture']['sources'].items():
        assert sha(root / 'scripts/fixtures/arena-input' / name) == digest
    assert sha(directory / 'SgArenaInputFixture.jar') == raw['admission_fixture']['jar_sha256']
    pids = [run['worker_pid']]
    for record in list(raw['servers'].values()) + raw['intentional_restarts']:
        assert sha(directory / record['log_file']) == record['log_sha256']; pids.append(record['pid'])
    assert all(record['exit_code'] == 0 for record in raw['servers'].values())
    assert raw['intentional_restarts'][0]['signal'] == 'SIGKILL'
    config = (directory / 'hub_b/plugins/StarGenesis/config.yml').read_text()
    secret = base64.b64decode(re.search(r'^    hub_a: "([^"]+)"$', config, re.M)[1], validate=True)
    assert 'allow-real-settlement: false' in config
    reviewed = {'kind': kind, 'mode': mode, 'checks': len(raw['checks']), 'passed': True}
    if mode == 'factory':
        assert len(raw['intentional_restarts']) == 3
        assert all(r['exit_code'] == 0 and r['signal'] is None for r in raw['intentional_restarts'][1:])
        for row in raw['intentional_restarts'][1:]:
            log = (directory / row['log_file']).read_text()
            assert 'Cannot load virtual factory or relay checkpoints' in log and 'StarGenesis ready' not in log
        admission = raw['factory_target_admission']
        receipt = directory / 'hub_b/plugins/StarGenesis/factory-relay/inbox-v1.checkpoint'
        reviewed['independent_review'] = factory_review.review_packet(admission, secret, receipt.read_bytes())
        assert not list((directory / 'hub_a/plugins/StarGenesis/factory-relay/outbox').glob('*.bin'))
        assert not (directory / 'hub_b/plugins/StarGenesis/factory-relay/transaction-v1.checkpoint').exists()
        factory = directory / 'hub_b/plugins/StarGenesis/factory-v1.checkpoint'
        old_factory = work / f'protocol-tasks-runtime-factory-{kind}-20261125/hub_b/plugins/StarGenesis/factory-v1.checkpoint'
        assert sha(factory) == sha(old_factory)
        replay = json.loads((probe / f'{kind}-exact-replay.json').read_text())
        assert replay['exact_replay_equal'] and replay['checkpoint_sha256'] == sha(factory)
        reviewed['pre_fix_final_checkpoint_sha256'] = sha(old_factory)
        reviewed['exact_replay'] = replay
        copy(receipt, relative + '/final-receipts.checkpoint')
        copy(factory, relative + '/final-factory.checkpoint')
        copy(probe / f'{kind}-exact-replay.json', relative + '/exact-replay.json')
    else:
        assert len(raw['intentional_restarts']) == 1
        assert sha(root / 'scripts/arena_cluster_runtime.mjs') == raw['arena_scenario_sha256']
        assert sha(root / 'scripts/arena_cluster_faults.py') == raw['etcd_harness_sha256']
        assert raw['arena_bootstrap']['owner'] == 'hub_a' and raw['arena_bootstrap']['peer_started'] is False
        assert raw['cluster_cleanup']['process_exit_code'] == 0
        for member in raw['cluster_cleanup']['closed']:
            assert member['exit_code'] == -15 and sha(member['log']) == member['sha256']; pids.append(member['pid'])
        reviewed['independent_review'] = {
            name: arena_review.review_packet(raw[field], raw['arena_room_id'], secret, verb, pending)
            for name, field, verb, pending in [('ingress', 'ingress_retry', 'match', 64),
                                               ('join', 'admission_join', 'join', 4),
                                               ('expiry', 'admission_expiry', 'leave', 4)]}
        for log in directory.with_name(directory.name + '-etcd').glob('*.log'):
            copy(log, relative + '/etcd-logs/' + log.name)
    reviewed['owned_pids_confirmed_exited'] = gone(pids); summary['runtime'].append(reviewed)
    copy(result_path, relative + '/result.json')
    for log in directory.glob('*.log'): copy(log, relative + '/logs/' + log.name)

for name in ['factory-storage-access-build-sequence-20261125.json', 'factory-storage-access-runtime-sequence-20261125.json',
             'factory-storage-access-runtime-launch-20261125.json', 'verify_factory_storage_access_20261125.py',
             'run_factory_storage_access_runtime_20261125.py', 'archive_factory_storage_access_20261125.py']:
    copy(work / name, name)
copy(work / 'audit_factory_storage_access_20261125.py', 'portable-auditor.py')
copy(work / 'protocol-tasks-factory-audit-20261125.py', 'factory-packet-review.py')
copy(work / 'protocol-tasks-arena-audit-20261125.py', 'arena-packet-review.py')

sources = set(builds['source_sha256']) | set(state['source_sha256']) | {
    'scripts/arena_cluster_faults.py', 'scripts/fixtures/ArenaClusterProbe.java',
    'stargenesis-paper/src/main/java/dev/stargenesis/paper/FactoryService.java',
    'stargenesis-paper/src/main/java/dev/stargenesis/paper/FactorySession.java',
    'stargenesis-paper/src/main/java/dev/stargenesis/paper/FactoryRelayPacketCodec.java',
    'stargenesis-sim/src/main/java/dev/stargenesis/sim/FactoryCheckpointCodec.java',
    'stargenesis-sim/src/main/java/dev/stargenesis/sim/FactoryWorld.java'}
for name in sorted(sources): copy(root / name, 'source/' + name)
for source, target, digest in copies:
    assert sha(source) == digest, source
    target.parent.mkdir(parents=True, exist_ok=True); shutil.copy2(source, target)

performance_path = work / 'p11-protocol-tasks-sequence-20261125.json'
performance = json.loads(performance_path.read_text())
performance_launch = json.loads((work / 'p11-protocol-tasks-launch-20261125.json').read_text())
pid = performance['worker_pid']; stat = Path('/proc', str(pid), 'stat')
overlap = {'observed_at': datetime.datetime.now(datetime.timezone.utc).isoformat(),
           'storage_build': builds, 'storage_runtime': state, 'performance_queue_snapshot': performance,
           'performance_worker_live': stat.exists(),
           'performance_worker_identity_matches': stat.exists() and stat.read_text().split()[21] == performance_launch['worker_start_ticks'],
           'note': 'These storage builds, POSIX/replay probes and four runtime regressions overlap frozen protocol-task P11 measurements. '
                   'Keep this activity in the eventual P11 archive; neither artifact inherits the other artifact\'s performance result.'}
(out / 'overlap.json').write_text(json.dumps(overlap, indent=2) + '\n')
(work / 'p11-protocol-tasks-overlap-factory-storage-access-20261125.json').write_text(json.dumps(overlap, indent=2) + '\n')
summary['files'] = {str(path.relative_to(out)): sha(path) for path in sorted(out.rglob('*')) if path.is_file()}
(out / 'manifest.json').write_text(json.dumps(summary['files'], indent=2) + '\n')
out.with_suffix('.json').write_text(json.dumps(summary, indent=2) + '\n')
summary['portable_audit'] = portable_review.review(out.with_suffix('.json'))
out.with_suffix('.json').write_text(json.dumps(summary, indent=2) + '\n')
assert portable_review.review(out.with_suffix('.json')) == summary['portable_audit']
print(json.dumps(summary['portable_audit']))
