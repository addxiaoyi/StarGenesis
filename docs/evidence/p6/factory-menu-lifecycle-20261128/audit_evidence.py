"""Portable verification of factory menu callback evidence and persisted roster state."""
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
sha = lambda value: hashlib.sha256(value).hexdigest()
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
    assert set(diff['changed']) == {'dev/stargenesis/paper/FactoryOrganizationMenu.class',
                                    'dev/stargenesis/paper/FactoryOrganizationMenu$OrganizationHolder.class'}
    for name, identical in diff['nested_instructions_identical'].items():
        class_name = name[:-6].replace('/', '.')
        texts = [re.sub(r'#\d+', '#', payload[label + '/disassembly/' + version + '-' + class_name + '.txt'].decode())
                 for version in ['baseline', 'current']]
        assert identical and texts[0] == texts[1]
assert all(record['exit_code'] == 0 for record in js('build-commands.json'))
for label in ['python-checks', 'boundaries', 'executed-script-syntax', 'script-syntax']:
    assert js(label + '-command.json')['exit_code'] == 0
assert 'Ran 32 tests' in payload['python-checks.log'].decode()
assert payload['boundaries.log'].decode().startswith('PASS:')

class Reader:
    def __init__(self, raw): self.raw, self.offset = raw, 0
    def take(self, size):
        assert 0 <= size <= len(self.raw) - self.offset
        value = self.raw[self.offset:self.offset + size]; self.offset += size; return value
    def number(self, fmt='>i'): return struct.unpack(fmt, self.take(struct.calcsize(fmt)))[0]
    def text(self, maximum=4096):
        length = self.number(); assert 0 <= length <= maximum
        return self.take(length).decode('utf-8')
    def identity(self): return str(uuid.UUID(bytes=self.take(16)))
    def end(self): assert self.offset == len(self.raw)

offline = lambda name: str(uuid.UUID(bytes=hashlib.md5(('OfflinePlayer:' + name).encode()).digest(), version=3))
owner, peer = [offline(name) for name in ['SgFactoryOwner', 'SgFactoryPeer']]
extras = ['00000000-0000-0000-0000-000000001234', '00000000-0000-0000-0000-000000005678']
java_uuid_key = lambda value: struct.unpack('>qq', uuid.UUID(value).bytes)
counts = dict(roster_records=0, factory_records=0)

def roster(encoded, expected):
    assert 44 <= len(encoded) <= 512 and sha(encoded[:-32]) == encoded[-32:].hex()
    data = Reader(encoded[:-32])
    assert [data.number(), data.number()] == [0x53474f52, 1]
    assert data.text(32) == 'lifecycle' and data.identity() == owner
    count = data.number(); assert 1 <= count <= 4
    members = [data.identity() for _ in range(count)]; data.end()
    assert members == sorted(expected, key=java_uuid_key)
    counts['roster_records'] += 1
    return members

def factory(encoded):
    """Decode this fresh, unadvanced v2 factory and independently rehash its state."""
    data = Reader(encoded)
    assert [data.number(), data.number()] == [0x53474643, 2]
    assert data.text(64) == 'factory-main'
    assert [data.number('>q') for _ in range(3)] == [72000, 24, 1000]
    assert data.number() == 64 and data.number() == 4
    members = [data.text(36) for _ in range(4)]
    assert members == sorted([owner, peer] + extras)
    assert data.number('>q') == 0 and data.number() == 1500000000 and data.number() == 0
    count = data.number(); assert count == 5
    balances = {}
    for _ in range(count):
        account = data.text(128); assert account not in balances
        resource_count = data.number(); assert 0 <= resource_count <= 4
        resources = {}
        for _ in range(resource_count):
            resource, amount = data.text(128), data.number('>q')
            assert resource not in resources and amount >= 0; resources[resource] = amount
        assert list(resources) == sorted(resources); balances[account] = resources
    assert list(balances) == sorted(balances)
    assert data.number() == 4096
    assert data.number() == data.number() == 0  # No transfers or bids.
    assert data.number('>B') == 1 and data.number() == data.number() == 0  # Seeded; no jobs or actions.
    state = encoded[8:data.offset]
    assert data.number('>q') == 0
    digest = data.text(64); data.end(); assert sha(state) == digest
    for member in members:
        suffix = member.replace('-', '')
        assert balances['player:' + suffix] == {'factory:component': 24, 'factory:ore': 8, 'factory:polymer': 16}
    assert balances['factory:treasury'] == {'factory:credit': 1000}
    counts['factory_records'] += 1
    return dict(members=members, tick=0, state_hash=digest, components=96, ore=32, polymer=64, credits=1000)

baseline_failures = {
    'delayed_success_does_not_reopen_closed_menu', 'delayed_success_does_not_replace_other_menu',
    'delayed_success_does_not_replace_new_roster_holder', 'stale_permission_check_does_not_close_other_menu',
    'close_button_works_while_refresh_pending', 'stale_rejection_does_not_unlock_new_holder',
    'stale_rejection_does_not_send_obsolete_retry'}
expected_rosters = {
    'initial': [owner], 'close-committed': [owner, peer], 'after-expired-old': [owner],
    'after-expired-current': [owner, peer], 'write-denied': [owner], 'write-retried': [owner, peer],
    'frozen': [owner, peer] + extras}
runs = {}
assert payload['executed-script.mjs'].rstrip() + b'\n' == payload['source/scripts/factory_menu_lifecycle_smoke.mjs']
for kind in ['baseline-paper', 'paper', 'folia']:
    raw = js(kind + '-result.json'); run = 'runtime-' + kind + '/'
    baseline = kind == 'baseline-paper'
    assert len(raw['checks']) == 26
    assert {name for name, passed in raw['checks'].items() if not passed} == (baseline_failures if baseline else set())
    assert raw['passed'] == (not baseline) and raw['lifecycle'] == ('failed' if baseline else 'completed')
    assert not raw.get('cleanup_error')
    assert js(kind + '-runtime-command.json')['exit_code'] == (1 if baseline else 0)
    assert raw['owners'] == [owner, peer] and raw['offline_fixture_members'] == extras
    assert raw['plugin_sha256'] == (inventory['baseline'] if baseline else inventory['artifacts'])['java21']
    assert raw['script_sha256'] == sha(payload['executed-script.mjs'])
    for name, digest in raw['fixture']['sources'].items():
        assert digest == sha(payload['source/scripts/fixtures/factory-menu/' + name])
    assert raw['fixture']['compile_exit'] == raw['fixture']['archive_exit'] == 0
    assert len(raw['lifecycles']) == 1
    assert all(life['ready'] and life['exit_code'] == 0 and life['signal'] is None for life in raw['lifecycles'])
    log = payload[run + 'server.log'].decode(); commands = payload[run + 'commands.log'].decode()
    assert sha(payload[run + 'server.log']) == raw['server_log_sha256']
    assert sha(payload[run + 'commands.log']) == raw['command_log_sha256']
    assert 'real-settlement=disabled' in log and 'SGFACTORYMENU ERROR' not in log and 'Could not pass event' not in log
    assert 'captured=9 released=9' in log
    held = re.findall(r'SGFACTORYMENU HELD ([a-z-]+)', log)
    released = re.findall(r'SGFACTORYMENU RELEASED ([a-z-]+)', log)
    finished = re.findall(r'SGFACTORYMENU FINISHED ([a-z-]+)', log)
    assert len(held) == len(set(held)) == 9 and sorted(held) == sorted(released) == sorted(finished)
    views = {tag: dict(organization=org == 'true', busy=busy == 'true', holder=holder)
             for tag, org, busy, holder in re.findall(r'SGFACTORYMENU VIEW (\S+) organization=(true|false) busy=(true|false) holder=(\d+)', log)}
    assert views['new-busy']['busy'] and views['after-old-rejection']['busy'] == (not baseline)
    assert views['new-busy']['holder'] == views['after-old-rejection']['holder']
    assert (views['new-roster']['holder'] == views['after-old-success']['holder']) == (not baseline)
    assert views['same-busy']['busy'] and not views['same-released']['busy']
    assert views['same-busy']['holder'] == views['same-released']['holder']
    assert ('已过期' in commands) and ('工厂操作等待持久化恢复' in commands)
    assert (raw['views']['after-close'] is not None) == baseline
    assert ('封闭生态实验室' in json.dumps(raw['views']['after-switch'], ensure_ascii=False)) == (not baseline)
    assert (raw['views']['after-permission-switch'] is None) == baseline
    delays = {}
    for task in ['expired-old', 'expired-current']:
        times = []
        for event in ['HELD', 'RELEASED']:
            match = re.search(r'\[(\d\d):(\d\d):(\d\d) INFO\].*?SGFACTORYMENU ' + event + ' ' + task + r'\n', log)
            assert match, (kind, task, event)
            h, m, s = map(int, match.groups()); times.append(h * 3600 + m * 60 + s)
        delays[task] = (times[1] - times[0]) % 86400
        assert 30 <= delays[task] < 60
    for label, expected in expected_rosters.items():
        encoded = payload[run + 'checkpoints/' + label + '.checkpoint']
        assert sha(encoded) == raw['checkpoints'][label]['sha256']
        roster(encoded, expected)
    roster(payload[run + 'plugins/StarGenesis/factory-organization-v1.checkpoint'], [owner, peer] + extras)
    state = factory(payload[run + 'checkpoints/factory-created.checkpoint'])
    assert payload[run + 'checkpoints/factory-created.checkpoint'] == payload[run + 'plugins/StarGenesis/factory-v1.checkpoint']
    factory(payload[run + 'plugins/StarGenesis/factory-v1.checkpoint'])
    assert json.loads(payload[run + 'ops.json']) == []
    assert 'allow-real-settlement: false' in payload[run + 'plugins/StarGenesis/config.yml'].decode()
    assert 'server-ip=127.0.0.1' in payload[run + 'server.properties'].decode()
    runs[kind] = dict(checks=26, failures=7 if baseline else 0, held_tasks=9, expiration_seconds=delays, factory=state)

triplets = 0
for name in [label + '.checkpoint' for label in expected_rosters] + ['factory-created.checkpoint']:
    assert len({payload['runtime-' + kind + '/checkpoints/' + name] for kind in runs}) == 1
    triplets += 1
processes = js('processes.json')
assert processes['all_exited'] and not processes['live_recorded_pids']
print(json.dumps(dict(passed=True, payload_files=len(payload), junit_per_jdk=1252, python_tests=32,
                      baseline_failed_checks=sorted(baseline_failures), runs=runs, independently_decoded=counts,
                      identical_record_triplets=triplets, recorded_processes_exited=len(processes['pids'])), indent=2))
