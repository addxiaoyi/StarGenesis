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
expected = 'deb6b69295102eec15e9dbbab5ed19948133bd7e6a9ceabe2d8fe48594b583e8'
sha = lambda path: hashlib.sha256(Path(path).read_bytes()).hexdigest()
sequences = {}
for name in ['p8-relay-ingress-runtime', 'relay-ingress-regression']:
    data = json.loads((work / f'{name}-sequence-20261125.json').read_text())
    assert data['lifecycle'] == 'completed' and data['passed'] and data['plugin_sha256'] == expected
    assert not Path('/proc', str(data['worker_pid'])).exists()
    sequences[name] = data
assert sha(work / 'p8-relay-ingress-java21.jar') == expected
out = root / 'docs/evidence/p8/relay-ingress-20261125'
assert not out.exists() and not out.with_suffix('.json').exists()
out.mkdir()

def copy(source, relative):
    target = out / relative
    target.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(source, target)

def review_packet(record, room, secret, verb, pending):
    packet = base64.b64decode(record['original_packet'], validate=True)
    assert 64 <= len(packet) <= 8192 and hashlib.sha256(packet).hexdigest() == record['packet_sha256']
    body = packet[:-32]
    assert hmac.compare_digest(hmac.digest(secret, body, 'sha256'), packet[-32:])
    offset = 0
    def take(count):
        nonlocal offset
        value = body[offset:offset + count]
        assert len(value) == count
        offset += count
        return value
    def number(fmt):
        return struct.unpack(fmt, take(struct.calcsize(fmt)))[0]
    def text():
        return take(number('>H')).decode('utf-8')
    assert (number('>i'), number('>i'), number('>B')) == (0x53474143, 3, 0)
    assert [text(), text(), text()] == ['hub_b', 'hub_a', 'runtime_test']
    request, actor = str(uuid.UUID(bytes=take(16))), str(uuid.UUID(bytes=take(16)))
    created, expires = number('>q'), number('>q')
    arguments = [text() for _ in range(number('>B'))]
    assert offset == len(body) and request == record['request_id']
    assert actor == 'd0b5e70c-681a-3409-b706-b8dcb1ff5dce' and expires - created == 30_000
    assert arguments == {'match': ['match', room], 'join': ['join', room, '1', 'red:2'],
                         'leave': ['leave', room, '4']}[verb]
    seen = [int(row['seen']) for row in record['observations']]
    assert len(seen) == 4 and all(a < b for a, b in zip(seen, seen[1:]))
    assert all(row['pending'] == pending for row in record['observations'])
    return {'request_id': request, 'actor_id': actor, 'arguments': arguments,
            'created_at_millis': created, 'expires_at_millis': expires, 'lifetime_millis': 30_000,
            'hmac_verified_locally': True, 'observed_retries': 3, 'held_pending': pending,
            'scope': 'Signature verified against the temporary test configuration. Secret is not archived.'}

summary = {
    'phase': 'Bound unauthenticated relay work before scheduling and verification',
    'created_at': datetime.datetime.now(datetime.timezone.utc).isoformat(),
    'plugin_sha256': expected, 'builds': {}, 'runtime': {}, 'shared_transport_regression': [],
    'scope': ['Shared local host, synthetic offline clients; unrelated Minecraft and P11 benchmark workloads retained.',
              'Trusted console-only fixture invokes the production plugin-message callback with 2000 invalid HMAC frames. This is not a network or proxy denial-of-service benchmark.',
              'A separate fixture holds actual ingress permits for all local carriers. Original signed requests travel through Velocity; repeated arrivals preserve the source outbox and room, then complete after release.',
              'Carrier admission is separate from authenticated actor admission. Global capacity can still be exhausted by multiple carriers; notifications remain best effort.',
              'No human, complete anti-cheat, target-hardware, performance, machine-power-loss or real-settlement acceptance.'],
    'limits': {'global_pending': 128, 'per_carrier_pending': 16, 'maximum_payload_bytes': 8192,
               'global_burst_and_frames_per_second': 256, 'carrier_burst_and_frames_per_second': 64,
               'maximum_carriers': 4096, 'idle_seconds': 60, 'maximum_queue_seconds': 5,
               'rejection_warning_interval_seconds': 10},
    'node_tests': 49, 'targeted_java_tests': 8, 'benchmark_auditor_tests': 8, 'endurance_auditor_tests': 10,
}
for sequence in sequences.values():
    for run in sequence['runs']:
        assert run['exit_code'] == 0 and run['passed'] and not Path('/proc', str(run['worker_pid'])).exists()
        result_path = Path(run['command'][run['command'].index('--result') + 1])
        directory = Path(run['command'][run['command'].index('--directory') + 1])
        raw = json.loads(result_path.read_text())
        assert raw['passed'] and not raw.get('error') and all(raw['checks'].values()) and raw['plugin_jar_sha256'] == expected
        assert sha(root / 'scripts/protocol_proxy_smoke.mjs') == raw['benchmark_script_sha256']
        pids = [value['pid'] for value in raw['servers'].values()] + [value['pid'] for value in raw['intentional_restarts']]
        assert all(record['exit_code'] == 0 for record in raw['servers'].values())
        mode = run.get('mode', 'arena')
        destination = f'{mode}-{run["kind"]}'
        if mode == 'arena':
            assert len(raw['checks']) == 36
            assert sha(root / 'scripts/arena_cluster_runtime.mjs') == raw['arena_scenario_sha256']
            assert sha(root / 'scripts/arena_cluster_faults.py') == raw['etcd_harness_sha256']
            for name, digest in raw['admission_fixture']['sources'].items():
                assert sha(root / 'scripts/fixtures/arena-input' / name) == digest
            assert sha(directory / 'SgArenaInputFixture.jar') == raw['admission_fixture']['jar_sha256']
            pids += [value['pid'] for value in raw['cluster_cleanup']['closed']]
            config = (directory / 'hub_b/plugins/StarGenesis/config.yml').read_text()
            secret = base64.b64decode(re.search(r'^    hub_a: "([^"]+)"$', config, re.M)[1], validate=True)
            packets = {name: review_packet(raw[field], raw['arena_room_id'], secret, verb, pending)
                       for name, field, verb, pending in [('ingress', 'ingress_retry', 'match', 64),
                                                        ('join', 'admission_join', 'join', 4),
                                                        ('expiry', 'admission_expiry', 'leave', 4)]}
            assert raw['ingress_retry']['flood_frames'] == 2000
            assert raw['ingress_retry']['first_carrier_pending'] == 16
            assert raw['ingress_retry']['total_pending_with_other_carrier'] == 17
            assert raw['ingress_retry']['rejection_warnings'] == 1
            summary['runtime'][run['kind']] = {'passed': True, 'checks': len(raw['checks']),
                'independent_packet_review': packets, 'owned_pids_confirmed_exited': pids,
                'expiry_elapsed_millis': raw['admission_expiry']['elapsed_millis']}
            for log in directory.with_name(directory.name + '-etcd').glob('*.log'):
                copy(log, f'{destination}/logs/{log.name}')
        else:
            assert len(raw['checks']) == (12 if mode == 'protocol' else 11)
            summary['shared_transport_regression'].append({'mode': mode, 'kind': run['kind'],
                'passed': True, 'checks': len(raw['checks']), 'owned_pids_confirmed_exited': pids})
        assert all(not Path('/proc', str(pid)).exists() for pid in pids)
        copy(result_path, f'{destination}/result.json')
        for log in directory.glob('*.log'):
            copy(log, f'{destination}/logs/{log.name}')

for jdk in [21, 25]:
    prefix = f'p8-relay-ingress-java{jdk}-20261125'
    data = json.loads((work / f'{prefix}.json').read_text())
    assert data['counts'] == dict(tests=462, failures=0, errors=0, skipped=0)
    assert data['signing_checks'] == 28 and data['signing_exit_code'] == 0
    assert data['plugin_sha256'] == sha(work / f'p8-relay-ingress-java{jdk}.jar')
    summary['builds'][str(jdk)] = data
    for suffix in ['.json', '-verify.log', '-signing.log']:
        copy(work / f'{prefix}{suffix}', f'java{jdk}{suffix}')
for suffix in ['targeted', 'node', 'boundaries', 'benchmark-auditor', 'endurance-auditor']:
    copy(work / f'p8-relay-ingress-{suffix}-20261125.log', suffix + '.log')
copy(work / 'p8-relay-ingress-jar-diff-20261125.json', 'jar-entry-diff.json')
for prefix in sequences:
    copy(work / f'{prefix}-sequence-20261125.json', prefix + '-sequence.json')
for name in ['run_p8_relay_ingress_20261125.py', 'run_relay_ingress_regression_20261125.py',
             'verify_relay_ingress_20261125.py', 'archive_relay_ingress_20261125.py']:
    copy(work / name, name)
for name in ['scripts/protocol_proxy_smoke.mjs', 'scripts/arena_cluster_runtime.mjs', 'scripts/arena_cluster_faults.py',
             'scripts/fixtures/arena-input/ArenaInputFixture.java', 'scripts/fixtures/arena-input/plugin.yml',
             'stargenesis-paper/src/main/java/dev/stargenesis/paper/RelayIngressQueue.java',
             'stargenesis-paper/src/main/java/dev/stargenesis/paper/ProtocolNetworkService.java',
             'stargenesis-paper/src/main/java/dev/stargenesis/paper/ProtocolRelayProxyFrame.java',
             'stargenesis-paper/src/main/java/dev/stargenesis/paper/ArenaCommandRelayService.java',
             'stargenesis-paper/src/main/java/dev/stargenesis/paper/FactoryCommandRelayService.java',
             'stargenesis-paper/src/test/java/dev/stargenesis/paper/RelayIngressQueueTest.java']:
    copy(root / name, 'source/' + name)
summary['files'] = {str(p.relative_to(out)): sha(p) for p in sorted(out.rglob('*')) if p.is_file()}
(out / 'manifest.json').write_text(json.dumps(summary['files'], indent=2) + '\n')
out.with_suffix('.json').write_text(json.dumps(summary, indent=2) + '\n')
print(json.dumps({'runtime': summary['runtime'], 'regression': summary['shared_transport_regression'],
                  'files': len(summary['files'])}))
