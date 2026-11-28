"""Portable verification of protocol source worker, storage and recovery observations."""
import base64
import hashlib
import importlib.util
import io
import json
from pathlib import Path
import re
import sys
import tarfile
import xml.etree.ElementTree as ET

sys.dont_write_bytecode = True
base = Path(sys.argv[1]).resolve()
sha = lambda value: hashlib.sha256(value).hexdigest()
inventory = json.loads((base / 'inventory.json').read_text())
for name, expected in inventory['files'].items():
    file = base / name
    assert file.resolve().is_relative_to(base) and not file.is_symlink()
    raw = file.read_bytes()
    assert expected == {'bytes': len(raw), 'sha256': sha(raw)}, name
with tarfile.open(base / 'payload.tar.gz') as archive:
    members = archive.getmembers()
    assert all(member.isfile() for member in members)
    assert len(members) == len({member.name for member in members})
    payload = {member.name: archive.extractfile(member).read() for member in members}
assert set(payload) == set(inventory['payload'])
for name, raw in payload.items():
    assert inventory['payload'][name] == {'bytes': len(raw), 'sha256': sha(raw)}, name

def obj(name):
    return json.loads(payload[name])

def text(name):
    return payload[name].decode()

def junit(name):
    with tarfile.open(fileobj=io.BytesIO(payload[name])) as archive:
        suites = [ET.fromstring(archive.extractfile(member).read()) for member in archive.getmembers()
                  if member.isfile() and Path(member.name).name.startswith('TEST-') and member.name.endswith('.xml')]
    return suites, {key: sum(int(suite.get(key, 0)) for suite in suites)
                    for key in ['tests', 'failures', 'errors', 'skipped']}

for jdk in ['java21', 'java25']:
    suites, counts = junit(jdk + '/reports.tar.gz')
    assert counts == {'tests': 1320, 'failures': 0, 'errors': 0, 'skipped': 0} and len(suites) == 130
    assert obj(jdk + '/build.json')['junit'] == dict(counts, suites=130)
    assert obj(jdk + '/build.json')['plugin_sha256'] == inventory['artifacts'][jdk]
    concurrency = [suite for suite in suites if suite.get('name', '').endswith('ProtocolRelayOutboxWorkerTest')]
    assert len(concurrency) == 1 and len(concurrency[0].findall('testcase')) == 17
    final = 'final-' + jdk + '/'
    _, counts = junit(final + 'reports.tar.gz')
    assert counts == {'tests': 17, 'failures': 0, 'errors': 0, 'skipped': 0}
    assert obj(final + 'build.json')['plugin_sha256'] == inventory['final_artifacts'][jdk]
    assert obj(final + 'build.json')['changed_entries_from_full_verified_jar'] == [
        'dev/stargenesis/paper/ProtocolRelayOutboxService.class']
    before = re.sub(r'#\d+', '#', text(final + 'verified.javap.txt'))
    after = re.sub(r'#\d+', '#', text(final + 'final.javap.txt'))
    assert before.replace('Interrupted while waiting for factory outbox to stop',
                          'Interrupted while waiting for protocol outbox to stop') == after
    diff = obj('jar-diff.json')[jdk]
    assert not diff['removed'] and all(diff['nested_instructions_identical'].values())
    assert all('Fixture' not in name and 'Gate' not in name for name in diff['added'])
source = 'stargenesis-paper/src/main/java/dev/stargenesis/paper/ProtocolRelayOutboxService.java'
assert text('verified-source/' + source).replace('Interrupted while waiting for factory outbox to stop',
    'Interrupted while waiting for protocol outbox to stop') == text('source/' + source)
assert 'Tests run: 133, Failures: 0, Errors: 0, Skipped: 0' in text('focused-final.log')
assert 'Ran 32 tests' in text('support-checks.log') and '\nOK\n' in text('support-checks.log')
assert obj('support-checks-command.json')['exit_code'] == 0

spec = importlib.util.spec_from_file_location('review', base / 'protocol_review.py')
review = importlib.util.module_from_spec(spec)
spec.loader.exec_module(review)
decoded = {name: review.inbox(raw) for name, raw in payload.items() if name.startswith('runtime-') and
           (name.endswith('.state') or name.endswith('.checkpoint'))}
local = obj('local-verification.json')
for name, record in local['inbox_records'].items():
    value = decoded[name]
    assert record == {'sha256': value['file_sha256'], 'owner': value['owner'],
                      'messages': len(value['entries']), 'receipts': len(value['receipts'])}

def verify_packet(value, recorded_sha, identity):
    raw = base64.b64decode(value, validate=True)
    assert sha(raw) == recorded_sha
    packet = review.packet(raw)
    assert packet['message_id'] == identity
    return packet

def bound(packet, record):
    assert record['owner'] == packet['recipient']
    assert record['receipts'][packet['message_id']] == packet['expires']
    assert any(row['payload'] == packet['payload'] and row['sender'] == packet['sender'] for row in record['entries'])

runtime = {}
for label, expected_checks in [('baseline-paper', 30), ('proxy-paper', 95), ('worker-paper', 34),
                               ('proxy-corrected-paper', 104), ('proxy-folia', 104)]:
    raw = obj(label + '-result.json')
    prefix = 'runtime-' + label + '/'
    old = label == 'baseline-paper'
    faulty = label == 'proxy-paper'
    assert len(raw['checks']) == expected_checks
    assert sum(not passed for passed in raw['checks'].values()) == (8 if old else 0)
    assert raw['passed'] == (not old and not faulty)
    assert raw.get('error', '').startswith('Error: Timed out waiting for active message saved and acknowledged') if faulty else not raw.get('error')
    assert raw['plugin_jar_sha256'] == inventory['baseline' if old else 'artifacts']['java21']
    snapshot = 'first-source/' if old or faulty else 'source/'
    assert raw['benchmark_script_sha256'] == sha(payload[snapshot + 'scripts/protocol_proxy_smoke.mjs'])
    for name, digest in raw['protocol_outbox_fixture']['sources'].items():
        path = snapshot + 'scripts/fixtures/protocol-outbox-worker/' + name
        if path not in payload:
            path = 'source/scripts/fixtures/protocol-outbox-worker/' + name
        assert digest == sha(payload[path]), (label, name)
    servers = list(raw['servers'].values()) + raw.get('intentional_restarts', []) + raw.get('protocol_source_restarts', [])
    for record in servers:
        assert sha(payload[prefix + record['log_file']]) == record['log_sha256']
        assert record['exit_code'] == 0 or record.get('signal') == 'SIGKILL'
    worker = raw['protocol_outbox_worker']
    logs = '\n'.join(text(prefix + record['log_file']) for record in servers if record.get('name') == 'hub_a' or record in raw.get('protocol_source_restarts', []))
    for observation in worker['observations']:
        tag = observation['label']
        assert observation['storage_on_worker'] == observation['heartbeat_before_release'] == (not old)
        assert ('SGPROTOCOLOUTBOX HELD ' + tag + (' global=true' if old else ' global=false thread=StarGenesis-protocol-outbox')) in logs
        assert (logs.index('SGPROTOCOLOUTBOX HEARTBEAT ' + tag) < logs.index('SGPROTOCOLOUTBOX RELEASED ' + tag)) == (not old)
    packets = {row['label']: verify_packet(row['packet_base64'], row['packet_sha256'], row['message_id']) for row in worker['packets']}
    states = {}
    for name, record in worker['snapshots'].items():
        state = decoded[prefix + record['file']]
        assert state['file_sha256'] == record['sha256']
        states[name] = state
    bound(packets['save'], states['after-save'])
    bound(packets['ack'], states['before-ack'])
    assert states['before-ack'] == states['after-ack'] == states['after-replay'] == states['after-cleanup']
    assert packets['expired']['message_id'] not in states['after-cleanup']['receipts']
    if not old and not faulty:
        bound(packets['expiry'], states['after-expiry'])
        assert states['after-expiry'] == states['before-shutdown']
        bound(packets['shutdown'], states['after-restart'])
        assert packets['shutdown']['message_id'] not in states['before-shutdown']['receipts']
        before_entries = states['initial']['entries']
        assert len(states['after-restart']['entries']) == len(before_entries) + 4
        assert not any(row['payload'] in ['8:sequence=2:93', '8:sequence=2:95'] for row in states['after-restart']['entries'])
        assert len(raw['protocol_source_restarts']) == 1
        assert 'SGPROTOCOLOUTBOX ERROR' not in logs and 'Protocol outbox worker failed' not in logs
        runtime[label] = {'checks': expected_checks,
                          'normal_exits': sum(record['exit_code'] == 0 for record in servers),
                          'owned_crashes': sum(record.get('signal') == 'SIGKILL' for record in servers)}
    candidates = [row['packet_base64'] for row in worker['packets']]
    candidates += [row['encoded'] for row in raw.get('protocol_task_admission', {}).get('packets', [])]
    candidates += [row['packet'] for row in raw.get('relay_outbox_paths', {}).get('faults', [])]
    for value, recorded in zip(dict.fromkeys(candidates), local['packets'][label], strict=True):
        packet = review.packet(base64.b64decode(value, validate=True))
        assert recorded == dict(packet, hmac_verified=True)
    if 'protocol_task_admission' in raw:
        submission = raw['submission_admission']
        assert (submission['attempts'], submission['first_actor_pending'], submission['total_pending_with_other_actor'],
                submission['rejected'], submission['executed_after_drain']) == (2000, 4, 5, 1996, 5)
        for flood in raw['protocol_task_admission']['floods']:
            assert flood['attempts'] == 2000 and flood['rejected'] + flood['first_pending'] == 2000
            assert flood['total_pending'] == flood['first_pending'] + 1 == flood['executed']
        for name, digest in raw['protocol_task_admission']['checkpoints'].items():
            assert sha(payload[prefix + 'protocol-task-checkpoints/' + name + '.state']) == digest
        for fault in raw['relay_outbox_paths']['faults']:
            packet = verify_packet(fault['packet'], fault['packet_sha256'], fault['message_id'])
            states = {name: decoded[prefix + record['file']] for name, record in fault['snapshots'].items()}
            assert all(states[name]['file_sha256'] == record['sha256'] for name, record in fault['snapshots'].items())
            bound(packet, states['blocked'])
            assert states['blocked'] == states['repaired'] and states['before_replay'] == states['replayed']
            assert not states['replayed']['entries'] and packet['message_id'] in states['replayed']['receipts']
            assert fault['no_terminal_reply'] and fault['response_read_rejected'] and fault['dispatch_read_rejected']
    if not faulty:
        assert obj(prefix + 'protocol-data-files.json')['hub_a/plugins/StarGenesis'] == {}

processes = obj('processes.json')
assert processes['all_exited'] and not processes['live_recorded_pids']
result = {'passed': True, 'base_commit': inventory['base_commit'], 'payload_files': len(payload),
          'full_junit_tests_per_jdk_before_diagnostic_correction': 1320, 'focused_tests': 133,
          'new_concurrency_tests': 17, 'final_focused_tests_per_jdk': 17, 'python_tests': 32,
          'runtime': runtime, 'runtime_checks': sum(record['checks'] for record in runtime.values()),
          'independently_decoded_inbox_records': len(decoded),
          'temporary_packet_hmac_checks': sum(map(len, local['packets'].values())),
          'recorded_pids_exited': len(processes['pids']), 'runtime_artifacts': inventory['artifacts'],
          'final_artifacts': inventory['final_artifacts'], 'goal_complete': False}
print(json.dumps(result, ensure_ascii=False, indent=2))
