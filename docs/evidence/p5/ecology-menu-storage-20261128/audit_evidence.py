"""Portable audit of ecology menu storage, historical migrations and exact state retention."""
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
spec = importlib.util.spec_from_file_location('ecology_review', root / 'ecology_review.py')
review = importlib.util.module_from_spec(spec); spec.loader.exec_module(review)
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
    assert all(name.startswith(('dev/stargenesis/paper/EcosystemMenu', 'dev/stargenesis/paper/EcologyRecipeMenu')) for name in diff['changed'])
    assert {'dev/stargenesis/paper/' + name + '.class' for name in ['EcosystemMenu', 'EcologyRecipeMenu']} <= set(diff['changed'])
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

current_key = 'ecosystem-checkpoint-v4'
records = current_states = old_states = intentionally_invalid = 0
number = lambda value, fmt='q': struct.pack('>' + fmt, value)
def text(value):
    raw = value.encode('utf-8'); return number(len(raw), 'i') + raw

def legacy(data):
    """Independently parse and rehash fixed initial v1/v2/v3 fixtures."""
    global old_states
    reader = review.Reader(data)
    assert reader.number('>I') == 0x53474543
    version = reader.number('>i'); assert 1 <= version <= 3
    settings_start = reader.offset
    world, seed = reader.text(64), reader.number('>q')
    assert [reader.number(fmt) for fmt in ['>i', '>q', '>q', '>i', '>i']] == [24, 3000, 128, 8, 6]
    if version >= 2:
        assert reader.number('>i') == 24
    assert reader.number('>i') == 180 and reader.number('>i') == 3
    founders = [([reader.number('>i') for _ in range(4)], reader.number('>q')) for _ in range(3)]
    assert founders == [([3, 1, 48, 4], 1), ([2, 1, 72, 6], 1), ([1, 1, 96, 8], 2)]
    if version == 3:
        assert [reader.number('>i') for _ in range(3)] == [0, 0, 0]
    settings = data[settings_start:reader.offset]
    if version >= 2:
        assert reader.number('>q') == 4
    assert reader.text(32) == 'ecology/' + str(version)
    assert reader.text(64) == world and reader.number('>q') == seed
    assert [reader.number('>q') for _ in range(3)] == [0, 128, 0]
    if version == 3:
        assert reader.number('>i') == 0
    assert [reader.number(fmt) for fmt in ['>i', '>i', '>q', '>i']] == [3, 3, 1, 2000]
    assert [reader.number('>q') for _ in range(5)] == [0, 0, 0, 0, 131]
    if version >= 2:
        assert [reader.number('>q') for _ in range(5)] == [0, 0, 4, 0, 4]
    digest = reader.text(64); organisms_start = reader.offset
    assert reader.number('>i') == 3
    for ident, (genome, energy) in enumerate(founders):
        assert reader.number('>q') == ident and [reader.number('>i') for _ in range(4)] == genome
        assert reader.number('>q') == 0 and reader.number('>q') == energy
    reader.end()
    state = text('ecology/' + str(version)) + settings + number(0) + number(128) + number(0)
    if version == 3:
        state += number(0, 'i')
    if version >= 2:
        state += b''.join(number(n) for n in [4, 0, 0, 0])
    state += b''.join(number(n) for n in [3, 0, 0, 0, 0]) + data[organisms_start:]
    assert sha(state) == digest
    old_states += 1
    return dict(version=version, world_id=world, seed=seed)

def player(data, owner, label):
    global records, current_states, intentionally_invalid
    assert hashlib.sha256(data[:-32]).digest() == data[-32:]
    reader = review.Reader(data[:-32])
    assert (reader.number('>I'), reader.number('>I'), reader.identity()) == (0x53475053, 1, owner)
    utf = lambda: reader.take(reader.number('>H')).decode()
    assert utf() == 'ecology'
    fields, states = {}, {}
    for _ in range(reader.count(4)):
        key = utf(); assert key not in fields and key in [f'ecosystem-checkpoint-v{i}' for i in range(1, 5)]
        fields[key] = reader.take(reader.count(65536))
    reader.end(); records += 1
    ident = uuid.UUID(owner).int
    seed = (ident >> 64) ^ (ident & ((1 << 64) - 1))
    if seed >= 1 << 63: seed -= 1 << 64
    for key, encoded in fields.items():
        if encoded == b'\x00':
            assert label in ['current-priority-input', 'current-priority'] and key != current_key
            intentionally_invalid += 1; continue
        if encoded[:4] != bytes.fromhex('53474543'):
            assert label in ['corrupt-current-input', 'corrupt-current-after'] and key == current_key
            repaired = bytearray(encoded); repaired[0] = 0x53
            review.ecology(bytes(repaired))
            intentionally_invalid += 1; continue
        if struct.unpack('>i', encoded[4:8])[0] == 4:
            value = review.ecology(encoded); current_states += 1
        else:
            value = legacy(encoded)
        assert value['world_id'] == 'eco-' + owner.replace('-', '') and value['seed'] == seed
        states[key] = value
    return fields, states

baseline_failures = {'reopen_current_does_not_replace_file', 'reopen_current_with_denied_writes',
    'recipe_return_with_denied_writes_opens_existing_ecosystem', 'recipe_return_read_failure_is_reported_and_keeps_draft',
    'bounded_gene_click_does_not_write_or_report_save_failure', 'bounded_gene_click_does_not_replace_identical_file',
    'current_field_ignores_obsolete_invalid_inner_fields', 'recovered_current_opens_without_write'}
baseline_failures |= {f'v{v}_migrated_reopen_does_not_write' for v in range(1, 5)}
raw, decoded = {}, {}
for kind in ['baseline', 'paper', 'folia']:
    is_baseline = kind == 'baseline'; result = js(kind + '-result.json'); directory = 'runtime-' + kind
    source = 'baseline-script.mjs' if is_baseline else 'source/scripts/ecology_menu_storage_smoke.mjs'
    assert result['script_sha256'] == sha(payload[source])
    assert result['plugin_sha256'] == inventory['baseline' if is_baseline else 'artifacts']['java21']
    assert js(kind + '-runtime-command.json')['exit_code'] == (1 if is_baseline else 0)
    assert result['passed'] == (not is_baseline) and len(result['checks']) == 39
    failed = {name for name, ok in result['checks'].items() if not ok}
    # Initial script had one label typo; separately decode the actual saved maintenance value below.
    assert failed == (baseline_failures | {'real_gene_edit_retry_commits'} if is_baseline else set()), (kind, failed)
    assert len(result['lifecycles']) == 2 and all(item['ready'] for item in result['lifecycles'])
    assert result['lifecycles'][0]['signal'] == 'SIGKILL' and result['lifecycles'][1]['exit_code'] == 0
    assert not result.get('cleanup_error')
    for file, key in [('server.log', 'server_log_sha256'), ('commands.log', 'command_log_sha256')]:
        assert sha(payload[directory + '/' + file]) == result[key]
    assert js(directory + '/ops.json') == []
    assert 'allow-real-settlement: false' in payload[directory + '/plugins/StarGenesis/config.yml'].decode()
    for action in result['observations']:
        if not is_baseline:
            assert action['before'] == action['after'], (kind, action['label'])
            if 'opened' in action: assert action['opened']
            assert not any('未应用' in m or '无法保存或读取' in m for m in action.get('messages', []))
    for failure in result['failures']:
        assert failure['before_view'] == failure['after_view']
        if failure['label'] == 'recipe_return_read_failure':
            assert any('无法保存或读取' in m for m in failure['messages']) == (not is_baseline)
            assert ('Could not pass event' in failure['server_output']) == is_baseline
        else:
            assert any('无法保存或读取' in m for m in failure['messages'])
    assert len(result['migrations']) == 4
    assert len({m['current_sha256'] for m in result['migrations']}) == 1
    raw[kind], decoded[kind] = {}, {}
    for name, info in result['checkpoints'].items():
        data = payload[directory + '/checkpoints/' + name + '.state']
        assert sha(data) == info['sha256'] and info['domain'] == 'ecology'
        raw[kind][name] = data
        decoded[kind][name] = player(data, info['owner'], name)
    assert len(raw[kind]) == 28
    state = lambda name: decoded[kind][name][1][current_key]
    field = lambda name: decoded[kind][name][0][current_key]
    assert field('initial') == field('reset-retry')
    assert state('initial')['organisms'][0]['genome'] == [3, 1, 48, 4]
    assert state('gene-bound')['organisms'][0]['genome'] == [4, 1, 48, 4]
    assert state('gene-retry')['organisms'][0]['genome'] == [4, 2, 48, 4]
    assert raw[kind]['gene-write-denied'] == raw[kind]['gene-bound']
    assert raw[kind]['step-write-denied'] == raw[kind]['gene-retry']
    assert state('gene-retry')['tick'] == 0 and state('step-retry')['tick'] == 1
    assert raw[kind]['recipe-add-denied'] == raw[kind]['step-retry']
    assert raw[kind]['recipe-remove-denied'] == raw[kind]['recipe-added']
    assert len(state('recipe-added')['reactions']) == 1 and state('recipe-removed')['reactions'] == []
    assert state('recipe-added')['tick'] == state('recipe-removed')['tick'] == 1
    assert raw[kind]['recipe-removed'] == raw[kind]['step-retry']
    for version in range(1, 5):
        original, migrated = decoded[kind][f'v{version}-input'], decoded[kind][f'v{version}-migrated']
        key = f'ecosystem-checkpoint-v{version}'
        assert set(original[0]) == {key}
        assert struct.unpack('>i', original[0][key][4:8])[0] == version
        assert set(migrated[0]) == {key, current_key}
        if version < 4:
            assert migrated[0][key] == original[0][key]
        value = migrated[1][current_key]
        assert value['tick'] == 0 and value['population'] == 3 and value['conserved_matter'] == 131 and value['conserved_energy'] == 4
        assert len(value['species']) == 5 and value['initial_inventory'] == value['inventory'] == [0] * 5
        assert value['organisms'] == [dict(id=n, genome=g, age=0, energy=e, cell=0) for n, (g,e) in enumerate([
            ([3,1,48,4],1),([2,1,72,6],1),([1,1,96,8],2)])]
        assert value['cells'] == [(128,0)] + [(0,0)] * 63
        assert sha(migrated[0][current_key]) == result['migrations'][version - 1]['current_sha256']
    assert raw[kind]['current-priority-input'] == raw[kind]['current-priority']
    assert raw[kind]['corrupt-current-input'] == raw[kind]['corrupt-current-after']
    assert raw[kind]['before-crash'] == raw[kind]['precrash-step-denied'] == raw[kind]['recovered']
    assert state('recovered')['tick'] == 1 and len(state('recovered')['reactions']) == 1
    assert state('final')['tick'] == 2 and not state('final')['reactions']
    assert state('final')['conserved_matter'] == 131 and state('final')['energy_input'] == 48
    for who, name in [(0, 'final'), (1, 'peer-final')]:
        file = directory + '/plugins/StarGenesis/player-state/' + result['owners'][who] + '/ecology.state'
        assert payload[file] == raw[kind][name]
    if not is_baseline:
        for name in raw[kind]: assert raw[kind][name] == raw['baseline'][name], (kind, name)
assert raw['paper'] == raw['folia']
processes = js('processes.json'); assert processes['all_exited'] and not processes['live_recorded_pids']
print(json.dumps(dict(passed=True, payload_files=len(payload), junit_each_jdk=1252, python_tests=32,
    runtime_checks_per_server=39, baseline_product_failures=len(baseline_failures), baseline_label_typo=1,
    decoded_player_records=records, rehashed_current_checkpoints=current_states, rehashed_legacy_checkpoints=old_states,
    intentionally_invalid_inner_fields=intentionally_invalid, identical_record_triplets=len(raw['baseline']),
    observed_no_op_actions_per_server=len(js('paper-result.json')['observations']),
    recorded_processes_exited=len(processes['pids']),
    limitations='Shared host offline clients and prepared historical records; confirms decoding, migration, persistence and invariants. No human, physical power loss, simulation replay or latency benchmark.'), indent=2))
