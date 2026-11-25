from pathlib import Path
import base64
import datetime
import hashlib
import hmac
import json
import re
import shutil
import struct
import uuid

root = Path('/home/add/stargenesis')
work = root / '.work'
out = root / 'docs/evidence/p6/target-admission-20261125'
expected = {21: 'd3ccfc58a4f795b566384aed688a3d686fd84e01bfe893eac193b0fdc4c7522e',
            25: '7238e9d0d000f7127a27fc2af76f822cac3a58952f4cc6979d0850c2c4850f0d'}
sha = lambda path: hashlib.sha256(Path(path).read_bytes()).hexdigest()
assert not out.exists() and not out.with_suffix('.json').exists()
copies = []


def copy(source, relative):
    copies.append((Path(source), out / relative))


def gone(pids):
    assert all(not Path('/proc', str(pid)).exists() for pid in pids), pids
    return pids


def offline_uuid(name):
    return str(uuid.UUID(bytes=hashlib.md5(('OfflinePlayer:' + name).encode()).digest(), version=3))


class Reader:
    def __init__(self, body):
        self.body, self.offset = body, 0

    def take(self, length):
        assert 0 <= length <= len(self.body) - self.offset
        value = self.body[self.offset:self.offset + length]
        self.offset += length
        return value

    def number(self, fmt):
        return struct.unpack(fmt, self.take(struct.calcsize(fmt)))[0]

    def text(self, fmt, maximum):
        length = self.number(fmt)
        assert 0 <= length <= maximum
        return self.take(length).decode('utf-8')

    def identity(self):
        return str(uuid.UUID(bytes=self.take(16)))

    def end(self):
        assert self.offset == len(self.body)


def receipt_review(encoded, request, digest):
    assert 44 <= len(encoded) <= 18 * 1024 * 1024
    assert hashlib.sha256(encoded[:-32]).digest() == encoded[-32:]
    reader = Reader(encoded[:-32])
    assert (reader.number('>I'), reader.number('>I')) == (0x53474649, 1)
    count = reader.number('>i')
    assert 1 <= count <= 4096
    records = {}
    for _ in range(count):
        identity = reader.identity()
        assert identity not in records
        record = {'digest': reader.take(32).hex(), 'state': reader.number('>B'),
                  'response': reader.text('>i', 4096)}
        assert record['state'] == 1 and record['response']
        records[identity] = record
    reader.end()
    result = records[request]
    assert result['digest'] == digest and '生产任务已排入' in result['response']
    return {'records': count, 'all_done': True, 'request_id': request, **result,
            'checkpoint_sha256': hashlib.sha256(encoded).hexdigest()}


def review_packet(record, secret, receipt_bytes):
    packet = base64.b64decode(record['packet_base64'], validate=True)
    assert 64 <= len(packet) <= 8192 and hashlib.sha256(packet).hexdigest() == record['packet_sha256']
    body = packet[:-32]
    assert hmac.compare_digest(hmac.digest(secret, body, 'sha256'), packet[-32:])
    reader = Reader(body)
    assert (reader.number('>I'), reader.number('>I'), reader.number('>B')) == (0x53474643, 1, 0)
    source, target = reader.text('>H', 32), reader.text('>H', 32)
    assert (source, target) == ('hub_a', 'hub_b')
    request, actor = reader.identity(), reader.identity()
    count = reader.number('>B')
    assert 1 <= count <= 8
    arguments = [reader.text('>H', 512) for _ in range(count)]
    reader.end()
    assert actor == offline_uuid('SgRelaySource') == record['actor_id']
    assert record['other_actor_id'] == offline_uuid('SgRelayTarget')
    assert request == record['request_id']
    assert arguments == ['station', 'queue', 'factory:frame', '1', '1']
    assert int(record['next_retry_seen_nanos']) > int(record['first_retry_seen_nanos'])
    receipt = receipt_review(receipt_bytes, request, hashlib.sha256(body).hexdigest())
    return {'request_id': request, 'actor_id': actor, 'source': source, 'target': target,
            'arguments': arguments, 'hmac_verified_locally': True, 'completed_receipt': receipt,
            'scope': 'Verified HMAC against temporary local test configuration; secret is not archived. '
                     'Independent binary receipt decoding confirms the identical request body digest and DONE response. '
                     'Factory v1 requests contain no deadline. Target queue timeout is verified by controlled-clock unit tests.'}


build_path = work / 'factory-target-admission-build-sequence-20261125.json'
builds = json.loads(build_path.read_text())
assert builds['lifecycle'] == 'completed' and builds['passed']
gone([builds['worker_pid']])
for name, digest in builds['source_sha256'].items():
    assert sha(root / name) == digest
summary = {
    'phase': 'P6 bounded target factory execution and retry-preserving admission',
    'created_at': datetime.datetime.now(datetime.timezone.utc).isoformat(),
    'implementation_commit': 'ac58adb', 'plugin_sha256': expected[21], 'builds': {}, 'runtime': [],
    'targeted_java_tests': 18, 'node_tests': 49,
    'limits': {'global_pending': 256, 'per_actor_pending': 4, 'per_actor_burst': 8,
               'per_actor_tokens_per_second': 4, 'maximum_actors': 4096,
               'idle_seconds': 60, 'maximum_queue_seconds': 30},
    'scope': [
        'Shared local host, offline Minecraft clients, owned Paper/Folia backends and Velocity proxy. '
        'The frozen ledger-optimization P11 reserve20 benchmark and ac1f57 arena endurance run overlap this work.',
        'Local factory commands, organization menu inspections and authenticated peer executions share one actor gate before scheduling. '
        'Console work is bounded too. The gate is independent of source submission and transport carrier gates.',
        'Console-only test diagnostics mix 2000 local, menu and peer requests for one actor; only four plus one other-actor request are scheduled.',
        'Real signed requests retry through Velocity while the target actor quota is held. '
        'The original source packet, ledger and receipt stay unchanged until quota release. '
        'No terminal acknowledgement or new receipt is written for target overload.',
        'Controlled-clock and controlled-scheduler tests cover a 30-second queue deadline, unchanged storage, original-request retry, '
        'shutdown, rejected scheduling, failed persistence and throwing response callbacks. Minecraft runtime is not stalled for 30 seconds.',
        'The existing factory protocol has no wire deadline. Its durable retry, action-sequence and expected-tick behavior are retained.',
        'Both runtime scenarios continue through checkpoint-write failure, receipt-write failure, owned target SIGKILL, startup refusal, '
        'recovery and cross-tick replay without duplicate resource mutation.',
        'No human, complete anti-cheat, network flood, machine power-loss, target-hardware, isolated performance or real-settlement acceptance.'
    ]
}
for jdk, digest in expected.items():
    prefix = f'factory-target-admission-java{jdk}-20261125'
    data = json.loads((work / f'{prefix}.json').read_text())
    assert data['counts'] == dict(tests=474, failures=0, errors=0, skipped=0)
    assert data['plugin_sha256'] == digest == sha(work / f'factory-target-admission-java{jdk}.jar')
    assert data['signing_checks'] == 28 and data['signing_exit_code'] == 0
    summary['builds'][str(jdk)] = data
    for suffix in ['.json', '-verify.log', '-signing.log']:
        copy(work / f'{prefix}{suffix}', f'java{jdk}{suffix}')
assert sha(root / 'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar') == expected[21]

state_path = work / 'factory-target-admission-runtime-sequence-20261125.json'
state = json.loads(state_path.read_text())
assert state['lifecycle'] == 'completed' and state['passed'] and len(state['runs']) == 2
assert state['plugin_sha256'] == expected[21]
gone([state['worker_pid']])
for name, digest in state['source_sha256'].items():
    assert sha(root / name) == digest
for run in state['runs']:
    assert run['passed'] and run['exit_code'] == 0
    result_path = Path(run['command'][run['command'].index('--result') + 1])
    directory = Path(run['command'][run['command'].index('--directory') + 1])
    raw = json.loads(result_path.read_text())
    assert raw['passed'] and not raw.get('error') and len(raw['checks']) == 35 and all(raw['checks'].values())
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
    assert len(raw['intentional_restarts']) == 2
    assert raw['intentional_restarts'][0]['signal'] == 'SIGKILL'
    assert raw['intentional_restarts'][1]['exit_code'] == 0
    gone(pids)
    admission = raw['factory_target_admission']
    for key, value in {'attempts': 2000, 'first_actor_pending': 4, 'total_pending_with_other_actor': 5,
                       'rejected': 1996, 'completed_after_drain': 5}.items():
        assert admission[key] == value
    assert admission['checkpoint_before'] != admission['checkpoint_after']
    config = (directory / 'hub_b/plugins/StarGenesis/config.yml').read_text()
    secret = base64.b64decode(re.search(r'^    hub_a: "([^"]+)"$', config, re.M)[1], validate=True)
    receipt_path = directory / 'hub_b/plugins/StarGenesis/factory-relay/inbox-v1.checkpoint'
    packet_review = review_packet(admission, secret, receipt_path.read_bytes())
    assert not list((directory / 'hub_a/plugins/StarGenesis/factory-relay/outbox').glob('*.bin'))
    assert not (directory / 'hub_b/plugins/StarGenesis/factory-relay/transaction-v1.checkpoint').exists()
    summary['runtime'].append({'kind': run['kind'], 'checks': len(raw['checks']), 'passed': True,
                               'owned_pids_confirmed_exited': pids, 'independent_packet_review': packet_review})
    copy(result_path, run['kind'] + '/result.json')
    copy(receipt_path, run['kind'] + '/final-receipts.checkpoint')
    for log in directory.glob('*.log'):
        copy(log, run['kind'] + '/logs/' + log.name)
for name in ['factory-target-admission-build-sequence-20261125.json',
             'factory-target-admission-runtime-sequence-20261125.json',
             'verify_factory_target_admission_20261125.py', 'run_factory_target_admission_runtime_20261125.py',
             'archive_factory_target_admission_20261125.py']:
    copy(work / name, name)
copy(work / 'factory-target-admission-focused-20261125.log', 'focused-java-tests.log')
copy(work / 'factory-target-admission-node-20261125.log', 'node-tests.log')
copy(work / 'factory-target-admission-boundaries-20261125.log', 'boundaries.log')
source_files = set(builds['source_sha256']) | set(state['source_sha256']) | {
    'stargenesis-paper/src/test/java/dev/stargenesis/paper/PlayerRequestGateTest.java',
    'stargenesis-paper/src/main/java/dev/stargenesis/paper/FactoryCommandRelayService.java',
    'stargenesis-paper/src/main/java/dev/stargenesis/paper/FactoryRelayPacketCodec.java',
    'stargenesis-paper/src/main/java/dev/stargenesis/paper/FactoryRelayReceiptStore.java'}
for name in sorted(source_files):
    copy(root / name, 'source/' + name)
for source, destination in copies:
    destination.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(source, destination)
summary['files'] = {str(path.relative_to(out)): sha(path) for path in sorted(out.rglob('*')) if path.is_file()}
(out / 'manifest.json').write_text(json.dumps(summary['files'], indent=2) + '\n')
out.with_suffix('.json').write_text(json.dumps(summary, indent=2) + '\n')
print(json.dumps({'files': len(summary['files']), 'checks': [(r['kind'], r['checks']) for r in summary['runtime']]}))
