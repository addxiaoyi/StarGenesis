"""Portable independent audit of inbox identities, receipts, navigation and persistence."""
import hashlib
import io
import json
from pathlib import Path
import re
import struct
import sys
import tarfile
import uuid
import xml.etree.ElementTree as ET

root = Path(sys.argv[1]).resolve()
sha = lambda data: hashlib.sha256(data).hexdigest()
inventory = json.loads((root / 'inventory.json').read_text())
for name, record in inventory['files'].items():
    data = (root / name).read_bytes()
    assert len(data) == record['bytes'] and sha(data) == record['sha256'], name
with tarfile.open(root / 'payload.tar.gz') as archive:
    payload = {member.name: archive.extractfile(member).read() for member in archive.getmembers() if member.isfile()}
assert set(payload) == set(inventory['payload'])
for name, record in inventory['payload'].items():
    assert len(payload[name]) == record['bytes'] and sha(payload[name]) == record['sha256'], name
js = lambda name: json.loads(payload[name])
for label in ['java21', 'java25']:
    build = js(label + '/build.json')
    assert build['plugin_sha256'] == inventory['artifacts'][label]
    with tarfile.open(fileobj=io.BytesIO(payload[label + '/reports.tar.gz'])) as archive:
        reports = [ET.fromstring(archive.extractfile(member).read()) for member in archive.getmembers()
                   if '/TEST-' in member.name and member.name.endswith('.xml')]
    assert len(reports) == build['junit']['suites'] == 124
    for key in ['tests', 'failures', 'errors', 'skipped']:
        assert sum(int(report.get(key, 0)) for report in reports) == build['junit'][key]
    assert build['junit']['tests'] == 1252 and all(build['junit'][key] == 0 for key in ['failures', 'errors', 'skipped'])
    assert 'BUILD SUCCESS' in payload[label + '/verify.log'].decode()
    diff = js('jar-diff.json')[label]
    assert not diff['added'] and not diff['removed']
    assert set(diff['changed']) == {'dev/stargenesis/paper/' + n + '.class' for n in
                                   ['ProtocolInboxMenu', 'ProtocolInboxMenu$InboxHolder', 'ProtocolInboxStore']}
    for name, identical in diff['nested_instructions_identical'].items():
        class_name = name[:-6].replace('/', '.')
        texts = [re.sub(r'#\d+', '#', payload[label + '/disassembly/' + version + '-' + class_name + '.txt'].decode())
                 for version in ['baseline', 'current']]
        assert (texts[0] == texts[1]) == identical
assert all(record['exit_code'] == 0 for record in js('build-commands.json'))
for label in ['python-checks', 'boundaries', 'script-syntax']:
    assert js(label + '-command.json')['exit_code'] == 0
assert 'Ran 32 tests' in payload['python-checks.log'].decode()
assert payload['boundaries.log'].decode().startswith('PASS:')

class Reader:
    def __init__(self, data):
        self.data, self.offset = data, 0
    def take(self, length):
        assert 0 <= length <= len(self.data) - self.offset
        value = self.data[self.offset:self.offset + length]
        self.offset += length
        return value
    def number(self, fmt='i'):
        return struct.unpack('>' + fmt, self.take(struct.calcsize(fmt)))[0]
    def text(self, short=False):
        return self.take(self.number('H' if short else 'i')).decode('utf-8')
    def identity(self):
        return str(uuid.UUID(bytes=self.take(16)))
    def end(self):
        assert self.offset == len(self.data)

session = '10000000-0000-0000-0000-000000000001'
receipts = {'20000000-0000-0000-0000-' + str(n).zfill(12): 1893456000000 + n for n in [1, 2, 3]}
identity = lambda e: (e['session'], e['sender'], e['sentAt'], e['sequence'])
records = messages = corrupt_records = receipt_instances = 0

def decode(data, owner, corrupt=False):
    global records, messages, corrupt_records, receipt_instances
    assert hashlib.sha256(data[:-32]).digest() == data[-32:]
    reader = Reader(data[:-32])
    assert (reader.number(), reader.number(), reader.identity(), reader.text(True)) == (0x53475053, 1, owner, 'protocol-inbox')
    count = reader.number(); assert count in [0, 1]
    if count == 0:
        reader.end(); records += 1
        return dict(entries=[], receipts={})
    assert reader.text(True) == 'protocol-inbox-v1'
    inner = reader.take(reader.number()); reader.end()
    assert 28 <= len(inner) <= 600000
    reader = Reader(inner)
    assert (reader.number(), reader.number(), reader.identity()) == (0 if corrupt else 0x53475049, 2, owner)
    count = reader.number(); assert 0 <= count <= 128
    entries = []
    for _ in range(count):
        entry = dict(sequence=reader.number('q'), sentAt=reader.number('q'), expiresAt=reader.number('q'),
                     sender=reader.identity(), recipient=reader.identity(), protocol=reader.text(), payload=reader.text(),
                     senderName=reader.text(), session=reader.identity())
        assert entry['recipient'] == owner and entry['protocol'] == 'genesis:protocol'
        assert entry['sequence'] >= 0 and entry['sentAt'] >= 0 and 1 <= entry['expiresAt'] - entry['sentAt'] <= 72000
        assert len(entry['payload'].encode()) <= 4096 and len(entry['senderName']) <= 16
        match = re.fullmatch(r'8:sequence=(\d+):(\d+)', entry['payload']); assert match
        assert int(match[1]) == len(match[2])
        entries.append(entry)
    assert len(set(map(identity, entries))) == len(entries)
    receipt_count = reader.number(); assert 0 <= receipt_count <= 1700
    receipt_map = {}
    for _ in range(receipt_count):
        ident, expiry = reader.identity(), reader.number('q')
        assert ident not in receipt_map and expiry >= 0
        receipt_map[ident] = expiry
    reader.end()
    records += 1; messages += count; corrupt_records += int(corrupt); receipt_instances += receipt_count
    return dict(entries=entries, receipts=receipt_map)

def fixture(n, owners):
    return dict(sequence=n, sentAt=1, expiresAt=72001, sender=owners[1], recipient=owners[0], protocol='genesis:protocol',
                payload=f'8:sequence={len(str(n))}:{n}', senderName='SgInboxPeer', session=session)

def real(entry, sequence, owners):
    assert entry['sender'] == owners[1] and entry['recipient'] == owners[0]
    assert entry['senderName'] == 'SgInboxPeer' and entry['session'] != session
    assert entry['payload'] == f'8:sequence=4:{sequence}'
    assert entry['expiresAt'] - entry['sentAt'] == 1200

raw, decoded = {}, {}
expected_baseline_failures = {'next_retry_moves_one_page', 'previous_retry_moves_one_page',
    'stale_delete_refreshes_without_rewriting_or_removing_successor', 'empty_menu_clear_succeeds_without_write',
    'empty_command_clear_succeeds_without_write', 'empty_clear_does_not_replace_identical_file', 'close_does_not_read_inbox'}
expected_baseline_failures |= {f'inactive_{slot}_read_denied' for slot in [10, 46, 48, 49, 50, 52, 54, -999]}
for kind in ['baseline', 'baseline-confirmation', 'paper', 'folia']:
    baseline = kind.startswith('baseline')
    result = js(kind + '-result.json'); directory = 'runtime-' + kind
    source = 'baseline-script.mjs' if kind == 'baseline' else 'source/scripts/protocol_inbox_interactions_smoke.mjs'
    assert result['script_sha256'] == sha(payload[source])
    assert result['plugin_sha256'] == inventory['baseline' if baseline else 'artifacts']['java21']
    command = js(kind + '-runtime-command.json'); assert command['exit_code'] == (1 if baseline else 0)
    assert len(result['checks']) == 46 and result['passed'] == (not baseline)
    failures = {name for name, value in result['checks'].items() if not value}
    expected = expected_baseline_failures | ({'inactive_50_normal', 'inactive_52_normal'} if kind == 'baseline' else set())
    assert failures == (expected if baseline else set()), (kind, failures)
    assert len(result['no_op_actions']) == 20 and len(result['mutation_failures']) == 6
    assert len(result['lifecycles']) == 2 and all(item['ready'] for item in result['lifecycles'])
    assert result['lifecycles'][0]['signal'] == 'SIGKILL' and result['lifecycles'][1]['exit_code'] == 0
    assert not result.get('cleanup_error')
    for file, key in [('server.log', 'server_log_sha256'), ('commands.log', 'command_log_sha256')]:
        assert sha(payload[directory + '/' + file]) == result[key]
    assert js(directory + '/ops.json') == []
    assert 'allow-real-settlement: false' in payload[directory + '/plugins/StarGenesis/config.yml'].decode()
    for action in result['no_op_actions']:
        if not baseline:
            assert action['before'] == action['after'], (kind, action['label'])
            assert not any('无法保存或读取' in line or '收件箱操作' in line for line in action['messages'])
            if 'before_view' in action:
                assert action['after_view'] == (None if action['slot'] == 51 else action['before_view'])
        if action.get('unreadable'):
            assert 'ctime_ns' not in action['before']  # chmod itself intentionally changes ctime.
    for action in result['mutation_failures']:
        assert action['before_view'] == action['after_view']
        assert any('无法保存或读取' in line for line in action['messages'])
        assert not any('已清空' in line for line in action['messages'])
    for failure in result['navigation_failures']:
        expected_page = 3 if failure['from'] == 1 else 1
        assert f'第 {expected_page if baseline else 2} / 3 页' in failure['retry_view']['slots'][49]
    assert result['empty_clear']['before']['sha256'] == result['empty_clear']['after']['sha256']
    assert (result['empty_clear']['before'] == result['empty_clear']['after']) == (not baseline)
    raw[kind], decoded[kind] = {}, {}
    for name, info in result['checkpoints'].items():
        data = payload[directory + '/checkpoints/' + name + '.state']
        assert sha(data) == info['sha256'] and info['domain'] == 'protocol-inbox'
        raw[kind][name] = data
        decoded[kind][name] = decode(data, info['owner'], name in ['corrupt-before', 'corrupt-after'])
    state = decoded[kind]; owners = result['owners']
    for name, checkpoint in state.items():
        assert checkpoint['receipts'] == ({} if name == 'peer-final' else receipts)
    expected_entries = {
        'fixture-100': range(100), 'next-retry': range(100), 'previous-retry': range(100),
        'delete_read_denied': range(100), 'delete_write_denied': range(100), 'delete-retry': range(1, 100),
        'stale-delete-before': range(2, 100), 'stale-delete-after': range(2, 100), 'page-clamped': range(45),
        'corrupt-before': range(45), 'corrupt-after': range(45), 'corrupt-retry': range(1, 45),
        'clear-retry': [], 'command-clear-retry': [], 'final': [], 'peer-final': []}
    for name, numbers in expected_entries.items():
        assert state[name]['entries'] == [fixture(n, owners) for n in numbers], (kind, name)
    assert state['arrival-9001']['entries'][:-1] == [fixture(n, owners) for n in range(2, 100)]
    real(state['arrival-9001']['entries'][-1], 9001, owners)
    assert state['arrival-delete']['entries'] == state['arrival-9001']['entries'][1:]
    for name in ['clear_write_denied', 'clear_read_denied']:
        assert raw[kind][name] == raw[kind]['arrival-delete']
    assert len(state['command_clear_write_denied']['entries']) == 1
    real(state['command_clear_write_denied']['entries'][0], 9002, owners)
    assert state['before-crash']['entries'][:-1] == state['corrupt-retry']['entries']
    real(state['before-crash']['entries'][-1], 9003, owners)
    assert raw[kind]['precrash_clear_write_denied'] == raw[kind]['before-crash'] == raw[kind]['recovered']
    assert state['postrestart-arrival']['entries'][:-1] == state['recovered']['entries']
    real(state['postrestart-arrival']['entries'][-1], 9004, owners)
    first_session = state['arrival-9001']['entries'][-1]['session']
    assert state['command_clear_write_denied']['entries'][0]['session'] == first_session == state['before-crash']['entries'][-1]['session']
    assert state['postrestart-arrival']['entries'][-1]['session'] != first_session
    assert raw[kind]['corrupt-before'] == raw[kind]['corrupt-after']
    for who, name in [(0, 'final'), (1, 'peer-final')]:
        file = directory + '/plugins/StarGenesis/player-state/' + owners[who] + '/protocol-inbox.state'
        assert payload[file] == raw[kind][name]

same_records = sorted(name for name in raw['paper'] if raw['paper'][name] == raw['folia'][name])
assert set(same_records) == set(expected_entries)
assert raw['baseline']['fixture-100'] == raw['baseline-confirmation']['fixture-100'] == raw['paper']['fixture-100']
processes = js('processes.json'); assert processes['all_exited'] and processes['live_recorded_pids'] == []
report = dict(passed=True, payload_files=len(payload), junit_each_jdk=1252, python_tests=32,
              runtime_checks_per_server=46, no_op_observations_per_server=20, mutation_failures_per_server=6,
              navigation_read_failures_per_server=2, decoded_player_records=records,
              decoded_message_instances=messages, decoded_receipt_instances=receipt_instances,
              deliberately_corrupt_inner_records=corrupt_records,
              identical_paper_folia_records=same_records, recorded_processes_exited=len(processes['pids']),
              baseline_confirmed_failing_checks=len(expected_baseline_failures),
              limitations='Fixture receipts prove preservation only, not new proxy delivery or replay acceptance. Real same-server messages have per-run ticks and session UUIDs. Shared host, offline clients, owned JVM SIGKILL; no human, physical power loss or latency benchmark.')
print(json.dumps(report, indent=2))
