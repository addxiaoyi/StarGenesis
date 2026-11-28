"""Portable verification of factory initial menu opens and post-mutation callback ownership."""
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
for label in ['python-checks', 'boundaries', 'script-syntax']:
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
    'initial_success_does_not_replace_later_menu', 'initial_success_does_not_reopen_closed_view',
    'initial_success_preserves_new_roster_holder', 'initial_stale_permission_check_preserves_other_menu',
    'initial_stale_rejection_does_not_send_obsolete_retry'}
expected_rosters = {
    'initial': [owner], 'after-initial-open': [owner], 'close-committed': [owner, peer], 'after-expired-old': [owner],
    'after-expired-current': [owner, peer], 'write-denied': [owner], 'write-retried': [owner, peer],
    'frozen': [owner, peer] + extras}

# The first harness observed both initial and post-mutation rejection messages in the
# inherited assertion. Only move its two observation starts; retain the complete original.
original = payload['baseline-script.mjs'].decode()
corrected = original.replace("const newBusy = await status(owner, 'new-busy'), oldMessages = owner.messages.length",
                             "const newBusy = await status(owner, 'new-busy')")
corrected = corrected.replace("  await release('expired-old'); const stillBusy",
                              "  const oldMessages = owner.messages.length\n  await release('expired-old'); const stillBusy")
corrected = corrected.replace("const sameBusy = await status(owner, 'same-busy'), sameMessages = owner.messages.length",
                              "const sameBusy = await status(owner, 'same-busy')")
corrected = corrected.replace("  await release('expired-current'); const sameReleased",
                              "  const sameMessages = owner.messages.length\n  await release('expired-current'); const sameReleased")
assert corrected.encode() == payload['source/scripts/factory_menu_lifecycle_smoke.mjs']
runs = {}
for kind in ['baseline-paper', 'baseline-final-paper', 'paper', 'folia']:
    raw = js(kind + '-result.json'); run = 'runtime-' + kind + '/'
    baseline = kind.startswith('baseline-')
    first_harness = kind == 'baseline-paper'
    failures = baseline_failures | ({'stale_rejection_does_not_send_obsolete_retry'} if first_harness else set())
    assert raw['initial_open_checks'] and len(raw['checks']) == 37
    assert {name for name, passed in raw['checks'].items() if not passed} == (failures if baseline else set())
    assert raw['passed'] == (not baseline) and raw['lifecycle'] == ('failed' if baseline else 'completed')
    assert not raw.get('cleanup_error')
    assert js(kind + '-runtime-command.json')['exit_code'] == (1 if baseline else 0)
    assert raw['owners'] == [owner, peer] and raw['offline_fixture_members'] == extras
    assert raw['plugin_sha256'] == (inventory['baseline'] if baseline else inventory['artifacts'])['java21']
    script = 'baseline-script.mjs' if first_harness else 'source/scripts/factory_menu_lifecycle_smoke.mjs'
    assert raw['script_sha256'] == sha(payload[script])
    for name, digest in raw['fixture']['sources'].items():
        assert digest == sha(payload['source/scripts/fixtures/factory-menu/' + name])
    assert raw['fixture']['compile_exit'] == raw['fixture']['archive_exit'] == 0
    assert len(raw['lifecycles']) == 1
    assert all(life['ready'] and life['exit_code'] == 0 and life['signal'] is None for life in raw['lifecycles'])
    log = payload[run + 'server.log'].decode(); commands = payload[run + 'commands.log'].decode()
    assert sha(payload[run + 'server.log']) == raw['server_log_sha256']
    assert sha(payload[run + 'commands.log']) == raw['command_log_sha256']
    assert 'real-settlement=disabled' in log and 'SGFACTORYMENU ERROR' not in log and 'Could not pass event' not in log
    assert 'captured=17 released=17' in log
    held = re.findall(r'SGFACTORYMENU HELD ([a-z-]+)', log)
    released = re.findall(r'SGFACTORYMENU RELEASED ([a-z-]+)', log)
    finished = re.findall(r'SGFACTORYMENU FINISHED ([a-z-]+)', log)
    assert len(held) == len(set(held)) == 17 and sorted(held) == sorted(released) == sorted(finished)
    views = {tag: dict(organization=org == 'true', busy=busy == 'true', holder=holder)
             for tag, org, busy, holder in re.findall(r'SGFACTORYMENU VIEW (\S+) organization=(true|false) busy=(true|false) holder=(\d+)', log)}
    assert views['new-busy'] == views['after-initial-old-rejection'] == views['after-old-rejection']
    assert views['new-busy']['busy']
    assert views['same-busy'] == views['after-initial-current-rejection'] and views['same-busy']['busy']
    assert not views['same-released']['busy'] and views['same-busy']['holder'] == views['same-released']['holder']
    assert views['new-roster'] == views['after-old-success']
    assert (views['initial-new-roster'] == views['initial-after-old-success']) == (not baseline)
    assert raw['views']['after-close'] is None and raw['views']['after-permission-switch'] is not None
    assert '封闭生态实验室' in json.dumps(raw['views']['after-switch'], ensure_ascii=False)
    assert (raw['views']['initial-close'] is not None) == baseline
    assert ('封闭生态实验室' in json.dumps(raw['views']['initial-switch'], ensure_ascii=False)) == (not baseline)
    assert (raw['views']['initial-permission-switch'] is None) == baseline
    def section(first, last):
        return commands.split('CONSOLE > factorymenudiag release ' + first + '\n', 1)[1].split(
            'CONSOLE > factorymenudiag release ' + last + '\n', 1)[0]
    assert ('已过期' in section('initial-expired-old', 'expired-old')) == baseline
    assert '已过期' not in section('expired-old', 'new-mutation')
    assert '已过期' in section('initial-expired-current', 'expired-current')
    current_reply = commands.split('CONSOLE > factorymenudiag release expired-current\n', 1)[1].split(
        'CONSOLE > factorymenudiag view ' + owner + ' same-released', 1)[0]
    assert '已过期' in current_reply and '工厂操作等待持久化恢复' in commands
    delays = {}
    for task in ['initial-expired-old', 'expired-old', 'initial-expired-current', 'expired-current']:
        times = []
        for event in ['HELD', 'RELEASED']:
            match = re.search(r'\[(\d\d):(\d\d):(\d\d) INFO\].*?SGFACTORYMENU ' + event + ' ' + task + r'\n', log)
            assert match, (kind, task, event)
            h, m, s = map(int, match.groups()); times.append(h * 3600 + m * 60 + s)
        delays[task] = (times[1] - times[0]) % 86400
        assert 30 <= delays[task] < 60
    for label, members in expected_rosters.items():
        encoded = payload[run + 'checkpoints/' + label + '.checkpoint']
        assert sha(encoded) == raw['checkpoints'][label]['sha256']
        roster(encoded, members)
    assert payload[run + 'checkpoints/initial.checkpoint'] == payload[run + 'checkpoints/after-initial-open.checkpoint']
    roster(payload[run + 'plugins/StarGenesis/factory-organization-v1.checkpoint'], [owner, peer] + extras)
    state = factory(payload[run + 'checkpoints/factory-created.checkpoint'])
    assert payload[run + 'checkpoints/factory-created.checkpoint'] == payload[run + 'plugins/StarGenesis/factory-v1.checkpoint']
    factory(payload[run + 'plugins/StarGenesis/factory-v1.checkpoint'])
    assert json.loads(payload[run + 'ops.json']) == []
    assert 'allow-real-settlement: false' in payload[run + 'plugins/StarGenesis/config.yml'].decode()
    assert 'server-ip=127.0.0.1' in payload[run + 'server.properties'].decode()
    runs[kind] = dict(checks=37, failures=len(failures) if baseline else 0, held_tasks=17, expiration_seconds=delays, factory=state)

matching = 0
for name in [label + '.checkpoint' for label in expected_rosters] + ['factory-created.checkpoint']:
    assert len({payload['runtime-' + kind + '/checkpoints/' + name] for kind in runs}) == 1
    matching += 1
processes = js('processes.json')
assert processes['all_exited'] and not processes['live_recorded_pids']
print(json.dumps(dict(passed=True, payload_files=len(payload), junit_per_jdk=1252, python_tests=32,
                      corrected_baseline_failed_checks=sorted(baseline_failures),
                      first_baseline_extra_failure='Inherited message window included the obsolete initial rejection; later post-mutation rejection emitted no message.',
                      runs=runs, independently_decoded=counts, identical_record_quartets=matching,
                      recorded_processes_exited=len(processes['pids'])), indent=2))
