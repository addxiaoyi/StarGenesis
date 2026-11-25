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
expected = 'b68dbafda2713ef0f7c45921a4d56cd35fffca91282d554c9ef09adc61a94539'
sha = lambda path: hashlib.sha256(Path(path).read_bytes()).hexdigest()
state_path = work / 'relay-submissions-runtime-sequence-20261125.json'
sequence = json.loads(state_path.read_text())
assert sequence['lifecycle'] == 'failed' and not sequence['passed'] and sequence['plugin_sha256'] == expected
assert len(sequence['runs']) == 5 and not Path('/proc', str(sequence['worker_pid'])).exists()
retry_path = work / 'relay-submissions-arena-retry2-sequence-20261125.json'
retry = json.loads(retry_path.read_text())
assert retry['lifecycle'] == 'completed' and retry['passed'] and retry['plugin_sha256'] == expected
assert len(retry['runs']) == 2 and not Path('/proc', str(retry['worker_pid'])).exists()
preserved = work / 'relay-submissions-before-bootstrap-20261125'
for name, digest in json.loads((preserved / 'manifest.json').read_text()).items():
    assert sha(preserved / name) == digest
for name, digest in retry['source_sha256'].items():
    assert sha(root / name) == digest
runs = sequence['runs'][:4] + retry['runs']
assert {(run['mode'], run['kind']) for run in runs} == {(mode, kind) for mode in ['protocol', 'factory', 'arena'] for kind in ['paper', 'folia']}
assert sha(work / 'relay-submissions-java21.jar') == expected
out = root / 'docs/evidence/p4/relay-submissions-20261125'
assert not out.exists() and not out.with_suffix('.json').exists()
copies = []
def copy(source, relative):
    copies.append((Path(source), out / relative))

def offline_uuid(name):
    return str(uuid.UUID(bytes=hashlib.md5(('OfflinePlayer:' + name).encode()).digest(), version=3))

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
    assert actor == offline_uuid('SgRelayTarget') and expires - created == 30_000
    assert arguments == {'match': ['match', room], 'join': ['join', room, '1', 'red:2'],
                         'leave': ['leave', room, '4']}[verb]
    seen = [int(row['seen']) for row in record['observations']]
    assert len(seen) == 4 and all(a < b for a, b in zip(seen, seen[1:]))
    assert all(row['pending'] == pending for row in record['observations'])
    return {'request_id': request, 'actor_id': actor, 'arguments': arguments,
            'created_at_millis': created, 'expires_at_millis': expires, 'lifetime_millis': 30_000,
            'hmac_verified_locally': True, 'observed_retries': 3, 'held_pending': pending,
            'scope': 'Signature verified against temporary test configuration; secret is not archived.'}

summary = {
    'phase': 'Bound new P4/P6/P8 relay submissions before global scheduling and outbox writes',
    'created_at': datetime.datetime.now(datetime.timezone.utc).isoformat(),
    'plugin_sha256': expected, 'builds': {}, 'runtime': [],
    'scope': ['Shared local host with synthetic offline clients. Unrelated Minecraft services and the frozen ledger-optimization P11 benchmark remained running.',
              'Console-only trusted diagnostics call the production shared submission method with 2000 no-op jobs from one actor and one from another. Four plus one tasks are scheduled; 1996 submissions are rejected before scheduling.',
              'The fixture holds four real submission permits while an actual client command uses each P4/P6/P8 entry point. Rejected commands leave all source outboxes unchanged; ordinary proxy delivery then succeeds after release.',
              'Expiry, shutdown and scheduler/operation/callback failures are unit-tested using a controlled clock/scheduler; runtime tests do not stall a Minecraft scheduler for 30 seconds.',
              'The source player gate, transport carrier gate and target room actor gate are separate in-memory node-local limits. Existing persistent retries do not acquire a source-submission permit.',
              'No network flood, human usability, complete anti-cheat, isolated performance, machine-power-loss or real-settlement acceptance.'],
    'limits': {'global_pending': 256, 'per_actor_pending': 4, 'per_actor_burst': 8,
               'per_actor_tokens_per_second': 4, 'maximum_actors': 4096,
               'idle_seconds': 60, 'maximum_queue_seconds': 30},
    'node_tests': 49, 'targeted_java_tests': 18,
}
for run in runs:
    assert run['exit_code'] == 0 and run['passed'] and not Path('/proc', str(run['worker_pid'])).exists()
    result_path = Path(run['command'][run['command'].index('--result') + 1])
    directory = Path(run['command'][run['command'].index('--directory') + 1])
    raw = json.loads(result_path.read_text())
    assert raw['passed'] and not raw.get('error') and all(raw['checks'].values()) and raw['plugin_jar_sha256'] == expected
    mode, kind = run['mode'], run['kind']
    script_root = root if mode == 'arena' else preserved
    assert sha(script_root / 'scripts/protocol_proxy_smoke.mjs') == raw['benchmark_script_sha256']
    assert len(raw['checks']) == {'protocol': 16, 'factory': 15, 'arena': 41}[mode]
    pids = [value['pid'] for value in raw['servers'].values()] + [value['pid'] for value in raw['intentional_restarts']]
    assert all(record['exit_code'] == 0 for record in raw['servers'].values())
    for record in list(raw['servers'].values()) + raw['intentional_restarts']:
        assert sha(directory / record['log_file']) == record['log_sha256']
    assert len(raw['intentional_restarts']) == (1 if mode == 'arena' else 0)
    assert all(record['signal'] == 'SIGKILL' and record['reason'] == 'intentional process crash' for record in raw['intentional_restarts'])
    for name, digest in raw['admission_fixture']['sources'].items():
        assert sha(root / 'scripts/fixtures/arena-input' / name) == digest
    assert sha(directory / 'SgArenaInputFixture.jar') == raw['admission_fixture']['jar_sha256']
    submission = raw['submission_admission']
    assert submission['actor_id'] == offline_uuid('SgRelaySource') and submission['other_actor_id'] == offline_uuid('SgRelayTarget')
    for key, value in {'attempts': 2000, 'first_actor_pending': 4, 'total_pending_with_other_actor': 5,
                       'rejected': 1996, 'executed_after_drain': 5}.items():
        assert submission[key] == value
    assert submission['outboxes_before'] == submission['outboxes_after']
    assert set(submission['outboxes_before']) == {'protocol-relay', 'factory-relay', 'arena-relay'}
    assert submission['rejected_command'] == {'protocol': '/genesis protocol relay hub_b ' + offline_uuid('SgRelayTarget') + ' 41',
                                             'factory': '/genesis factory remote hub_b status',
                                             'arena': '/genesis arena remote hub_b rooms'}[mode]
    record = {'mode': mode, 'kind': kind, 'passed': True, 'checks': len(raw['checks']),
              'benchmark_script_sha256': raw['benchmark_script_sha256'],
              'submission_admission': submission, 'owned_pids_confirmed_exited': pids}
    destination = mode + '-' + kind
    if mode == 'arena':
        assert raw['arena_bootstrap']['owner'] == 'hub_a' and raw['arena_bootstrap']['peer_started'] is False
        assert sha(root / 'scripts/arena_cluster_runtime.mjs') == raw['arena_scenario_sha256']
        assert sha(root / 'scripts/arena_cluster_faults.py') == raw['etcd_harness_sha256']
        assert raw['cluster_cleanup']['process_exit_code'] == 0
        assert all(value['exit_code'] in (0, -15) for value in raw['cluster_cleanup']['closed'])
        for member in raw['cluster_cleanup']['closed']:
            assert sha(member['log']) == member['sha256']
        pids += [value['pid'] for value in raw['cluster_cleanup']['closed']]
        config = (directory / 'hub_b/plugins/StarGenesis/config.yml').read_text()
        secret = base64.b64decode(re.search(r'^    hub_a: "([^"]+)"$', config, re.M)[1], validate=True)
        record['independent_packet_review'] = {
            name: review_packet(raw[field], raw['arena_room_id'], secret, verb, pending)
            for name, field, verb, pending in [('ingress', 'ingress_retry', 'match', 64),
                                              ('join', 'admission_join', 'join', 4),
                                              ('expiry', 'admission_expiry', 'leave', 4)]}
        for log in directory.with_name(directory.name + '-etcd').glob('*.log'):
            copy(log, f'{destination}/logs/{log.name}')
    assert all(not Path('/proc', str(pid)).exists() for pid in pids)
    summary['runtime'].append(record)
    copy(result_path, f'{destination}/result.json')
    for log in directory.glob('*.log'):
        copy(log, f'{destination}/logs/{log.name}')

failed_run = sequence['runs'][-1]
assert failed_run['mode'] == 'arena' and failed_run['kind'] == 'paper' and failed_run['exit_code'] == 1
failed_path = Path(failed_run['command'][failed_run['command'].index('--result') + 1])
failed = json.loads(failed_path.read_text())
assert not failed['passed'] and len(failed['checks']) == 7 and all(failed['checks'].values())
assert 'Timed out waiting for hub_a automatic takeover' in failed['error']
assert failed['plugin_jar_sha256'] == expected and not failed.get('arena_room_id')
failed_pids = [failed_run['worker_pid']] + [item['pid'] for item in failed['servers'].values()] + [item['pid'] for item in failed['cluster_cleanup']['closed']]
assert all(not Path('/proc', str(pid)).exists() for pid in failed_pids)
assert all(item['exit_code'] == 0 for item in failed['servers'].values()) and failed['cluster_cleanup']['process_exit_code'] == 0
assert all(item['exit_code'] == -15 for item in failed['cluster_cleanup']['closed'])
summary['preserved_failure'] = {
    'mode': 'arena', 'kind': 'paper', 'passed': False, 'checks_completed': 7,
    'error': failed['error'], 'benchmark_script_sha256': failed['benchmark_script_sha256'],
    'owned_pids_confirmed_exited': failed_pids,
    'observations': [
        'hub_a reported plugin readiness at 16:22:06 UTC, then failed its ownership fence at 16:22:07, before source submission checks at 16:22:24–26.',
        'hub_b took ownership at 16:22:27; the scenario still required hub_a and timed out before creating any room.',
        'The initial ownership-fence failure is unexplained by available logs; it is preserved and is not attributed to the source gate or host contention.',
        'The harness now waits for hub_a takeover and confirms its owner key in etcd before starting hub_b. This establishes the required initial state without assuming plugin readiness means ownership.',
        'Production JARs and cluster implementation were unchanged for retry. The four completed protocol/factory runs are retained; only both arena runs were scheduled again.'
    ]}
for source in preserved.rglob('*'):
    if source.is_file():
        copy(source, 'before-bootstrap/' + str(source.relative_to(preserved)))

bootstrap_failure = work / 'relay-submissions-bootstrap-reference-error-20261125'
for name, digest in json.loads((bootstrap_failure / 'manifest.json').read_text()).items():
    assert sha(bootstrap_failure / name) == digest
bootstrap_raw = json.loads((bootstrap_failure / 'result.json').read_text())
bootstrap_sequence = json.loads((bootstrap_failure / 'sequence.json').read_text())
assert not bootstrap_raw['passed'] and not bootstrap_raw['checks'] and bootstrap_raw['error'].startswith('ReferenceError: assert is not defined')
bootstrap_pids = [bootstrap_sequence['worker_pid'], bootstrap_sequence['runs'][0]['worker_pid']] + [item['pid'] for item in bootstrap_raw['servers'].values()] + [item['pid'] for item in bootstrap_raw['cluster_cleanup']['closed']]
assert all(not Path('/proc', str(pid)).exists() for pid in bootstrap_pids)
assert all(item['exit_code'] == 0 for item in bootstrap_raw['servers'].values()) and bootstrap_raw['cluster_cleanup']['process_exit_code'] == 0
assert sha(bootstrap_failure / 'protocol_proxy_smoke.mjs') == bootstrap_raw['benchmark_script_sha256']
summary['bootstrap_check_failure'] = {
    'passed': False, 'checks_completed': 0, 'error': bootstrap_raw['error'],
    'benchmark_script_sha256': bootstrap_raw['benchmark_script_sha256'],
    'owned_pids_confirmed_exited': bootstrap_pids,
    'resolution': 'The added bootstrap assertion referenced an unimported assert. It was replaced by an explicit check and Error before retry2. hub_a had acquired ownership; no peer or clients had started.'}
for source in bootstrap_failure.rglob('*'):
    if source.is_file():
        copy(source, 'bootstrap-reference-error/' + str(source.relative_to(bootstrap_failure)))

diagnostic = work / 'arena-bootstrap-diagnostic-20261125'
review = json.loads((diagnostic / 'review.json').read_text())
assert review['plugin_sha256'] == expected and review['exit_code'] == 0 and not review.get('error')
assert review['trace_review'] == {'separate_namespaces': 64, 'requests': 576, 'members_used': 3,
                                  'failed_fenced_transactions': 0, 'fenced_transactions': 192}
assert all(not Path('/proc', str(pid)).exists() for pid in [review['worker_pid'], review['probe_pid']] + [entry['pid'] for entry in review['cleanup']])
for member in review['cleanup']:
    assert member['exit_code'] == -15 and sha(member['log']) == member['sha256']
summary['bootstrap_diagnostic'] = {key: review[key] for key in ['scope', 'trace_review', 'conclusion', 'owned_pids_confirmed_exited']}
for name in ['run.py', 'traced_harness.py', 'ArenaBootstrapProbe.java', 'probe.log', 'result.json', 'review.json',
             'etcd/bootstrap-wire.jsonl', 'etcd/m0.log', 'etcd/m1.log', 'etcd/m2.log']:
    copy(diagnostic / name, 'bootstrap-diagnostic/' + name)

for jdk in [21, 25]:
    prefix = f'relay-submissions-java{jdk}-20261125'
    data = json.loads((work / f'{prefix}.json').read_text())
    assert data['counts'] == dict(tests=466, failures=0, errors=0, skipped=0)
    assert data['signing_checks'] == 28 and data['signing_exit_code'] == 0
    assert data['plugin_sha256'] == sha(work / f'relay-submissions-java{jdk}.jar')
    summary['builds'][str(jdk)] = data
    for suffix in ['.json', '-verify.log', '-signing.log']:
        copy(work / f'{prefix}{suffix}', f'java{jdk}{suffix}')
for suffix in ['targeted', 'node', 'boundaries']:
    copy(work / f'relay-submissions-{suffix}-20261125.log', suffix + '.log')
copy(work / 'relay-submissions-jar-diff-20261125.json', 'jar-entry-diff.json')
copy(state_path, 'sequence.json')
copy(retry_path, 'arena-retry-sequence.json')
for name in ['run_relay_submissions_20261125.py', 'run_relay_submissions_arena_retry2_20261125.py', 'verify_relay_submissions_20261125.py', 'archive_relay_submissions_20261125.py']:
    copy(work / name, name)
for name in ['scripts/protocol_proxy_smoke.mjs', 'scripts/arena_cluster_runtime.mjs', 'scripts/arena_cluster_faults.py',
             'scripts/fixtures/arena-input/ArenaInputFixture.java', 'scripts/fixtures/arena-input/plugin.yml',
             'stargenesis-paper/src/main/java/dev/stargenesis/paper/PlayerRequestGate.java',
             'stargenesis-paper/src/main/java/dev/stargenesis/paper/ProtocolNetworkService.java',
             'stargenesis-paper/src/main/java/dev/stargenesis/paper/ProtocolMenu.java',
             'stargenesis-paper/src/main/java/dev/stargenesis/paper/ArenaCommandRelayService.java',
             'stargenesis-paper/src/main/java/dev/stargenesis/paper/FactoryCommandRelayService.java',
             'stargenesis-paper/src/main/java/dev/stargenesis/paper/ArenaMatchService.java',
             'stargenesis-paper/src/test/java/dev/stargenesis/paper/PlayerRequestGateTest.java']:
    copy(root / name, 'source/' + name)
for source, target in copies:
    target.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(source, target)
summary['files'] = {str(p.relative_to(out)): sha(p) for p in sorted(out.rglob('*')) if p.is_file()}
(out / 'manifest.json').write_text(json.dumps(summary['files'], indent=2) + '\n')
out.with_suffix('.json').write_text(json.dumps(summary, indent=2) + '\n')
print(json.dumps({'runs': [(r['mode'], r['kind'], r['checks']) for r in summary['runtime']], 'files': len(summary['files'])}))
