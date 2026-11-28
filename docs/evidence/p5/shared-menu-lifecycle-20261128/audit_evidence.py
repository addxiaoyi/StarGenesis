"""Portable verification of shared ecology menu request ownership and persisted group state."""
import hashlib
import importlib.util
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
    assert 'dev/stargenesis/paper/SharedEcologyMenu.class' in diff['changed']
    assert all(name.startswith('dev/stargenesis/paper/SharedEcologyMenu') for name in diff['changed'])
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

spec = importlib.util.spec_from_file_location('ecology_review', root / 'ecology_review.py')
review = importlib.util.module_from_spec(spec); spec.loader.exec_module(review)
offline = lambda name: str(uuid.UUID(bytes=hashlib.md5(('OfflinePlayer:' + name).encode()).digest(), version=3))
owner, peer = [offline(name) for name in ['SgShareOwner', 'SgSharePeer']]
record_count = 0

def group(encoded, ident, members, tick):
    global record_count
    assert 73 <= len(encoded) <= 65792 and sha(encoded[:-32]) == encoded[-32:].hex()
    data = review.Reader(encoded[:-32])
    assert [data.number('>i'), data.number('>i')] == [0x53474547, 1]
    assert data.identity() == ident and data.identity() == owner
    count = data.number('>B'); assert 1 <= count <= 8
    roster = [data.identity() for _ in range(count)]
    assert roster == sorted(members)
    size = data.number('>i'); assert 8 <= size <= 65536
    inner = data.take(size); data.end()
    state = review.ecology(inner)
    group_uuid = uuid.UUID(ident)
    a, b = struct.unpack('>qq', group_uuid.bytes)
    assert state['seed'] == a ^ b and state['world_id'] == 'eco-shared-' + ident.replace('-', '')
    assert state['tick'] == tick and state['conserved_matter'] == 227
    assert state['conserved_energy'] == 4 + tick * 24 and state['energy_baseline'] == 4
    record_count += 1
    return state, inner

baseline_failures = {
    'initial_success_does_not_replace_later_menu', 'initial_stale_permission_check_does_not_close_later_menu',
    'initial_stale_rejection_does_not_send_retry',
    'select_locks_while_loading', 'select_duplicate_click_does_not_schedule',
    'back_locks_while_loading', 'back_duplicate_click_does_not_schedule',
    'cancel-disband_locks_while_loading', 'cancel-disband_duplicate_click_does_not_schedule',
    'close_button_works_during_command', 'detached_close_does_not_schedule_unused_inspection',
    'detached_switch_does_not_schedule_unused_inspection', 'close_button_works_during_post_command_refresh'}
expected = {'created': (0, [owner]), 'initial': (0, [owner, peer]), 'after-navigation': (0, [owner, peer]),
            'command-close': (1, [owner, peer]), 'command-switch': (2, [owner, peer]),
            'refresh-close': (3, [owner, peer]), 'write-failed': (3, [owner, peer]),
            'write-retry': (4, [owner, peer]), 'member-removed': (4, [owner]), 'final': (5, [owner, peer])}
runs = {}
for kind in ['baseline-paper', 'paper', 'folia']:
    raw = js(kind + '-result.json'); run = 'runtime-' + kind + '/'
    baseline = kind == 'baseline-paper'
    assert len(raw['checks']) == 35
    assert {name for name, passed in raw['checks'].items() if not passed} == (baseline_failures if baseline else set())
    assert raw['passed'] == (not baseline) and raw['lifecycle'] == ('failed' if baseline else 'completed')
    assert not raw.get('cleanup_error')
    assert js(kind + '-runtime-command.json')['exit_code'] == (1 if baseline else 0)
    assert raw['owners'] == [owner, peer]
    assert raw['plugin_sha256'] == (inventory['baseline'] if baseline else inventory['artifacts'])['java21']
    assert raw['script_sha256'] == sha(payload['source/scripts/shared_menu_lifecycle_smoke.mjs'])
    for name, digest in raw['fixture']['sources'].items():
        assert digest == sha(payload['source/scripts/fixtures/shared-menu/' + name])
    assert raw['fixture']['compile_exit'] == raw['fixture']['archive_exit'] == 0
    assert len(raw['lifecycles']) == 1
    assert all(life['ready'] and life['exit_code'] == 0 and life['signal'] is None for life in raw['lifecycles'])
    log = payload[run + 'server.log'].decode(); commands = payload[run + 'commands.log'].decode()
    assert sha(payload[run + 'server.log']) == raw['server_log_sha256']
    assert sha(payload[run + 'commands.log']) == raw['command_log_sha256']
    assert 'real-settlement=disabled' in log and 'SGSHAREDMENU ERROR' not in log and 'Could not pass event' not in log
    assert 'captured=12 released=12' in log
    held = re.findall(r'SGSHAREDMENU HELD ([a-z-]+)', log)
    released = re.findall(r'SGSHAREDMENU RELEASED ([a-z-]+)', log)
    finished = re.findall(r'SGSHAREDMENU FINISHED ([a-z-]+)', log)
    assert len(held) == len(set(held)) == 12 and sorted(held) == sorted(released) == sorted(finished)
    views = {tag: dict(shared=shared == 'true', busy=busy == 'true', holder=holder)
             for tag, shared, busy, holder in re.findall(r'SGSHAREDMENU VIEW (\S+) shared=(true|false) busy=(true|false) holder=(\d+)', log)}
    for label in ['select', 'back', 'cancel-disband']:
        assert views[label + '-pending']['shared'] and views[label + '-pending']['busy'] == (not baseline)
        assert not views[label + '-complete']['busy']
    assert views['expire-before']['holder'] == views['expire-after']['holder'] and not views['expire-after']['busy']
    assert '已过期' in commands and '共享生态未保存，旧状态仍有效' in commands
    assert '你不是该共享生态组成员' in commands and '旧步数请求未执行' in commands
    assert ('封闭生态实验室' in json.dumps(raw['views']['initial-switch'], ensure_ascii=False)) == (not baseline)
    assert (raw['views']['initial-permission'] is None) == baseline
    delays = {}
    for task in ['initial-expired', 'navigation-expired']:
        times = []
        for event in ['HELD', 'RELEASED']:
            match = re.search(r'\[(\d\d):(\d\d):(\d\d) INFO\].*?SGSHAREDMENU ' + event + ' ' + task + r'\n', log)
            assert match, (kind, task, event)
            h, m, s = map(int, match.groups()); times.append(h * 3600 + m * 60 + s)
        delays[task] = (times[1] - times[0]) % 86400
        assert 30 <= delays[task] < 60
    assert len(raw['observations']) == 5
    deltas = {}
    for observation in raw['observations']:
        label = observation['label']
        before, after = observation['before_count'], observation['after_count']
        # Counts come from the scheduler wrapper; match the console diagnostic source.
        assert any(f'SGSHAREDMENU COUNT {before}' in entry['reply'] for entry in raw['diagnostics'])
        assert any(f'SGSHAREDMENU COUNT {after}' in entry['reply'] for entry in raw['diagnostics'])
        assert after - before == (1 if baseline else 0)
        if 'before' in observation:
            assert observation['before'] == observation['after']
        deltas[label] = after - before
    states, inners = {}, {}
    for label, (tick, members) in expected.items():
        encoded = payload[run + 'checkpoints/' + label + '.eco']
        assert sha(encoded) == raw['checkpoints'][label]['sha256']
        states[label], inners[label] = group(encoded, raw['group_id'], members, tick)
    assert inners['created'] == inners['initial'] == inners['after-navigation']
    for first, second in [('initial', 'after-navigation'), ('refresh-close', 'write-failed')]:
        assert payload[run + 'checkpoints/' + first + '.eco'] == payload[run + 'checkpoints/' + second + '.eco']
    assert inners['write-retry'] == inners['member-removed']
    final = payload[run + 'plugins/StarGenesis/ecology-groups/' + raw['group_id'] + '.eco']
    assert final == payload[run + 'checkpoints/final.eco']
    group(final, raw['group_id'], [owner, peer], 5)
    assert json.loads(payload[run + 'ops.json']) == []
    assert 'allow-real-settlement: false' in payload[run + 'plugins/StarGenesis/config.yml'].decode()
    assert 'server-ip=127.0.0.1' in payload[run + 'server.properties'].decode()
    runs[kind] = dict(checks=35, failures=13 if baseline else 0, held_tasks=12, expiration_seconds=delays,
                     additional_scheduled_requests=deltas, final_group=raw['group_id'],
                     final_state_hash=states['final']['state_hash'], final_tick=5,
                     conserved_matter=states['final']['conserved_matter'], conserved_energy=states['final']['conserved_energy'])
processes = js('processes.json')
assert processes['all_exited'] and not processes['live_recorded_pids']
print(json.dumps(dict(passed=True, payload_files=len(payload), junit_per_jdk=1252, python_tests=32,
                      baseline_failed_checks=sorted(baseline_failures), runs=runs, independently_decoded_groups=record_count,
                      independently_rehashed_ecologies=record_count,
                      recorded_processes_exited=len(processes['pids'])), indent=2))
