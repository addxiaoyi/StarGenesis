from pathlib import Path
import base64
import datetime
import hashlib
import importlib.util
import json
import re
import shutil

root = Path('/home/add/stargenesis')
work = root / '.work'
out = root / 'docs/evidence/p4/task-queues-20261125'
expected = {21: 'eccf5e615a6f2a1a0289a1dfd985f058b96a05d396119a401c44b4a5ce70bc19',
            25: '44f6464894cfc83143591b352b66d65ee4496ea8525c5be3bd8c15263d1c7a5c'}
sha = lambda path: hashlib.sha256(Path(path).read_bytes()).hexdigest()
assert not out.exists() and not out.with_suffix('.json').exists()
copies = []


def copy(source, relative):
    source = Path(source)
    assert source.is_file(), source
    copies.append((source, out / relative, sha(source)))


def gone(pids):
    assert all(not Path('/proc', str(pid)).exists() for pid in pids), pids
    return pids


def load(name, file):
    spec = importlib.util.spec_from_file_location(name, file)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


protocol_review = load('protocol_review', work / 'protocol_tasks_review_20261125.py')
factory_review = load('factory_review', work / 'protocol-tasks-factory-audit-20261125.py')
arena_review = load('arena_review', work / 'protocol-tasks-arena-audit-20261125.py')
build_path = work / 'protocol-tasks-build-sequence-20261125.json'
builds = json.loads(build_path.read_text())
assert builds['lifecycle'] == 'completed' and builds['passed']
gone([builds['worker_pid']])
for name, digest in builds['source_sha256'].items():
    assert sha(root / name) == digest
summary = {
    'phase': 'P4 bounded sender, recipient, carrier and feedback task queues',
    'created_at': datetime.datetime.now(datetime.timezone.utc).isoformat(),
    'implementation_commit': '547e273', 'plugin_sha256': expected[21], 'builds': {}, 'runtime': [],
    'targeted_java_tests': 21, 'node_tests': 49,
    'limits': {'global_pending_per_queue': 256, 'maximum_actors_per_queue': 4096, 'idle_seconds': 60,
               'local_sender_and_recipient': {'per_actor_pending': 4, 'burst': 8, 'per_second': 4, 'queue_seconds': 30},
               'carrier_and_feedback': {'per_actor_pending': 16, 'burst': 64, 'per_second': 64, 'queue_seconds': 5}},
    'scope': [
        'Shared host with owned Paper/Folia backends, Velocity, offline Minecraft clients and local mTLS etcd. '
        'Frozen b535b3 ledger reserve20 performance work overlaps these runs. No current-artifact performance result.',
        'Local messages hold sender capacity across recipient preparation and global submission; local preparation and '
        'authenticated relay delivery share recipient capacity. Forwarded P4/P6/P8 frames and feedback each have separate queues.',
        'Controlled-clock/scheduler tests cover total bounds, deadlines across both schedulers, false/throwing schedulers, '
        'retirement racing with execution, shutdown and unchanged signed outbox on expired delivery. No real server stall is used.',
        'Console-only fixtures flood production queue entry points using held synthetic callbacks and hold production permits. '
        'Real commands and HMAC packets then test rejection, original-packet retry, another recipient, clearing and replay suppression.',
        'Protocol runtime retains existing delayed-offline delivery, denied player-state writes and target SIGKILL recovery. '
        'Factory and arena regressions exercise the shared forwarding and feedback changes with storage faults and takeover.',
        'HMAC secrets, private TLS keys, mutable server worlds and etcd databases are excluded from the archive.',
        'No human, complete anti-cheat, network flood, physical power-loss, isolated performance, target-hardware or real-settlement acceptance.'
    ]
}
for jdk, digest in expected.items():
    prefix = f'protocol-tasks-java{jdk}-20261125'
    data = json.loads((work / f'{prefix}.json').read_text())
    assert data['counts'] == dict(tests=492, failures=0, errors=0, skipped=0)
    assert data['plugin_sha256'] == digest == sha(work / f'protocol-tasks-java{jdk}.jar')
    assert data['signing_checks'] == 28 and data['signing_exit_code'] == 0
    summary['builds'][str(jdk)] = data
    for suffix in ['.json', '-verify.log', '-signing.log']:
        copy(work / f'{prefix}{suffix}', f'java{jdk}{suffix}')
assert sha(root / 'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar') == expected[21]

state_path = work / 'protocol-tasks-runtime-sequence-20261125.json'
state = json.loads(state_path.read_text())
assert state['lifecycle'] == 'completed' and state['passed'] and len(state['runs']) == 6
assert state['plugin_sha256'] == expected[21]
gone([state['worker_pid']])
for name, digest in state['source_sha256'].items():
    assert sha(root / name) == digest
for run in state['runs']:
    mode, kind = run['mode'], run['kind']
    relative = mode + '-' + kind
    assert run['passed'] and run['exit_code'] == 0
    result_path = Path(run['command'][run['command'].index('--result') + 1])
    directory = Path(run['command'][run['command'].index('--directory') + 1])
    raw = json.loads(result_path.read_text())
    assert raw['passed'] and not raw.get('error') and all(raw['checks'].values())
    assert len(raw['checks']) == {'protocol': 42, 'factory': 35, 'arena': 41}[mode]
    assert raw['plugin_jar_sha256'] == expected[21]
    assert sha(root / 'scripts/protocol_proxy_smoke.mjs') == raw['benchmark_script_sha256']
    for name, digest in raw['admission_fixture']['sources'].items():
        assert sha(root / 'scripts/fixtures/arena-input' / name) == digest
    assert sha(directory / 'SgArenaInputFixture.jar') == raw['admission_fixture']['jar_sha256']
    pids = [run['worker_pid']]
    for record in list(raw['servers'].values()) + raw['intentional_restarts']:
        assert sha(directory / record['log_file']) == record['log_sha256']
        pids.append(record['pid'])
    assert all(record['exit_code'] == 0 for record in raw['servers'].values())
    assert len(raw['intentional_restarts']) == (2 if mode == 'factory' else 1)
    assert raw['intentional_restarts'][0]['signal'] == 'SIGKILL'
    config = (directory / 'hub_b/plugins/StarGenesis/config.yml').read_text()
    secret = base64.b64decode(re.search(r'^    hub_a: "([^"]+)"$', config, re.M)[1], validate=True)
    assert 'allow-real-settlement: false' in config
    reviewed = {'kind': kind, 'mode': mode, 'checks': len(raw['checks']), 'passed': True}
    if mode == 'protocol':
        admission = raw['protocol_task_admission']
        assert admission['sender_id'] == factory_review.offline_uuid('SgRelaySource')
        assert admission['recipient_id'] == factory_review.offline_uuid('SgRelayTarget')
        assert admission['local_sender_id'] == factory_review.offline_uuid('SgProtocolLocal')
        for flood, gate, limit in zip(admission['floods'], ['submissions', 'recipients', 'forwarding', 'notifications'], [4, 4, 16, 16]):
            assert flood == dict(gate=gate, attempts=2000, first_pending=limit, total_pending=limit + 1,
                                 rejected=2000 - limit, executed=limit + 1)
        reviewed['independent_review'] = protocol_review.review(directory, admission, secret)
        for path in (directory / 'protocol-task-checkpoints').glob('*.state'):
            copy(path, relative + '/checkpoints/' + path.name)
        assert not list((directory / 'hub_a/plugins/StarGenesis/protocol-relay/outbox').glob('*.bin'))
    elif mode == 'factory':
        assert raw['intentional_restarts'][1]['exit_code'] == 0
        admission = raw['factory_target_admission']
        for key, value in dict(attempts=2000, first_actor_pending=4, total_pending_with_other_actor=5,
                               rejected=1996, completed_after_drain=5).items():
            assert admission[key] == value
        receipt = directory / 'hub_b/plugins/StarGenesis/factory-relay/inbox-v1.checkpoint'
        reviewed['independent_review'] = factory_review.review_packet(admission, secret, receipt.read_bytes())
        assert not list((directory / 'hub_a/plugins/StarGenesis/factory-relay/outbox').glob('*.bin'))
        assert not (directory / 'hub_b/plugins/StarGenesis/factory-relay/transaction-v1.checkpoint').exists()
        copy(receipt, relative + '/final-receipts.checkpoint')
    else:
        assert sha(root / 'scripts/arena_cluster_runtime.mjs') == raw['arena_scenario_sha256']
        assert sha(root / 'scripts/arena_cluster_faults.py') == raw['etcd_harness_sha256']
        assert raw['arena_bootstrap']['owner'] == 'hub_a' and raw['arena_bootstrap']['peer_started'] is False
        assert raw['cluster_cleanup']['process_exit_code'] == 0
        for member in raw['cluster_cleanup']['closed']:
            assert member['exit_code'] == -15 and sha(member['log']) == member['sha256']
            pids.append(member['pid'])
        reviewed['independent_review'] = {
            name: arena_review.review_packet(raw[field], raw['arena_room_id'], secret, verb, pending)
            for name, field, verb, pending in [('ingress', 'ingress_retry', 'match', 64),
                                               ('join', 'admission_join', 'join', 4),
                                               ('expiry', 'admission_expiry', 'leave', 4)]}
        for log in directory.with_name(directory.name + '-etcd').glob('*.log'):
            copy(log, relative + '/etcd-logs/' + log.name)
    reviewed['owned_pids_confirmed_exited'] = gone(pids)
    summary['runtime'].append(reviewed)
    copy(result_path, relative + '/result.json')
    for log in directory.glob('*.log'):
        copy(log, relative + '/logs/' + log.name)
for name in ['protocol-tasks-build-sequence-20261125.json', 'protocol-tasks-runtime-sequence-20261125.json',
             'verify_protocol_tasks_20261125.py', 'run_protocol_tasks_runtime_20261125.py',
             'archive_protocol_tasks_20261125.py', 'protocol_tasks_review_20261125.py',
             'protocol-tasks-factory-audit-20261125.py', 'protocol-tasks-arena-audit-20261125.py']:
    copy(work / name, name)
copy(work / 'protocol-task-queues-focused-20261125.log', 'focused-java-tests.log')
copy(work / 'protocol-tasks-node-20261125.log', 'node-tests.log')
copy(work / 'protocol-tasks-boundaries-20261125.log', 'boundaries.log')
sources = set(builds['source_sha256']) | set(state['source_sha256']) | {
    'scripts/arena_cluster_faults.py', 'scripts/fixtures/ArenaClusterProbe.java',
    'stargenesis-paper/src/main/java/dev/stargenesis/paper/PlayerStateFileStore.java',
    'stargenesis-paper/src/main/java/dev/stargenesis/paper/ProtocolInboxCheckpointCodec.java',
    'stargenesis-paper/src/main/java/dev/stargenesis/paper/ProtocolInboxCheckpoint.java',
    'stargenesis-paper/src/main/java/dev/stargenesis/paper/ProtocolRelayPacketCodec.java'}
for name in sorted(sources):
    copy(root / name, 'source/' + name)
for source, target, digest in copies:
    assert sha(source) == digest
    target.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(source, target)
summary['files'] = {str(path.relative_to(out)): sha(path) for path in sorted(out.rglob('*')) if path.is_file()}
(out / 'manifest.json').write_text(json.dumps(summary['files'], indent=2) + '\n')
out.with_suffix('.json').write_text(json.dumps(summary, indent=2) + '\n')
print(json.dumps({'files': len(summary['files']), 'runtime': [(r['mode'], r['kind'], r['checks']) for r in summary['runtime']]}))
