from pathlib import Path
import datetime
import hashlib
import json
import re
import shutil
import struct
import uuid

root = Path('/home/add/stargenesis')
work = root / '.work'
out = root / 'docs/evidence/p5/input-admission-20261125'
expected = {21: 'd5a3c2d3e78bb8c471cc9abc7b44c3b6966be3c5dff4bf92c03a7eff656bcf63',
            25: '54711073611db78877283f24c30032b78fd83009adc5050401ac1e466cbcc7c7'}
sha = lambda path: hashlib.sha256(Path(path).read_bytes()).hexdigest()
assert not out.exists() and not out.with_suffix('.json').exists()
copies = []


def copy(source, relative):
    copies.append((Path(source), out / relative))


def gone(pids):
    assert all(not Path('/proc', str(pid)).exists() for pid in pids), pids
    return pids


class Reader:
    def __init__(self, body):
        self.body, self.offset = body, 0

    def take(self, count):
        assert 0 <= count <= len(self.body) - self.offset
        value = self.body[self.offset:self.offset + count]
        self.offset += count
        return value

    def number(self, fmt):
        return struct.unpack(fmt, self.take(struct.calcsize(fmt)))[0]

    def count(self, maximum, minimum=0):
        count = self.number('>i')
        assert minimum <= count <= maximum
        return count

    def text(self, maximum):
        return self.take(self.count(maximum)).decode('utf-8')

    def identity(self):
        return str(uuid.UUID(bytes=self.take(16)))

    def end(self):
        assert self.offset == len(self.body)


def ecology(encoded):
    assert 8 <= len(encoded) <= 65_536
    data = Reader(encoded)
    assert (data.number('>I'), data.number('>I')) == (0x53474543, 4)
    world, seed = data.text(64), data.number('>q')
    maximum_population, maximum_steps = data.number('>i'), data.number('>q')
    assert 1 <= maximum_population <= 256 and maximum_steps > 0
    initial_nutrient = data.number('>q')
    data.take(16)  # decomposition, reproduction, energy input and mutation settings
    founders = data.count(256, 1)
    data.take(founders * 24)  # four genome ints and initial energy
    species = []
    for _ in range(data.count(64)):
        species.append((data.text(128), data.number('>q')))
    assert len({name for name, _ in species}) == len(species)
    assert all(mass > 0 for _, mass in species)
    for _ in range(data.count(48)):
        data.text(128)
        assert data.number('>i') > 0
        for _side in range(2):
            indices = set()
            for _entry in range(data.count(16, 1)):
                index, count = data.number('>B'), data.number('>i')
                assert 0 <= index < len(species) and index not in indices and count > 0
                indices.add(index)

    def inventory():
        assert data.count(64) == len(species)
        values = []
        for index in range(len(species)):
            assert data.number('>B') == index
            value = data.number('>q')
            assert value >= 0
            values.append(value)
        return values

    initial_inventory = inventory()
    energy_baseline = data.number('>q')
    assert data.text(32) == 'ecology/4' and data.text(64) == world and data.number('>q') == seed
    tick, nutrient, waste = (data.number('>q') for _ in range(3))
    assert 0 <= tick <= maximum_steps and nutrient >= 0 and waste >= 0
    current_inventory = inventory()
    assert data.count(64) == 64
    cells = []
    for index in range(64):
        assert data.number('>i') == index
        food, discarded = data.number('>q'), data.number('>q')
        assert food >= 0 and discarded >= 0
        cells.append((food, discarded))
    assert sum(cell[0] for cell in cells) == nutrient and sum(cell[1] for cell in cells) == waste
    population, species_count = data.number('>i'), data.number('>i')
    mean_energy, mean_assimilation = data.number('>q'), data.number('>i')
    births, deaths, consumed, decomposed, matter, available, input_energy, organism_energy, heat, energy = (
        data.number('>q') for _ in range(10))
    assert all(value >= 0 for value in [births, deaths, consumed, decomposed, matter, available,
                                      input_energy, organism_energy, heat, energy])
    state_hash = data.text(64)
    assert re.fullmatch(r'[0-9a-f]{64}', state_hash)
    assert data.count(maximum_population) == population
    organisms = []
    previous_id = -1
    for _ in range(population):
        identity = data.number('>q')
        genome = tuple(data.number('>i') for _ in range(4))
        age, stored_energy, cell = data.number('>q'), data.number('>q'), data.number('>i')
        assert previous_id < identity and 0 <= age < genome[2] and stored_energy >= 0 and 0 <= cell < 64
        previous_id = identity
        organisms.append((genome, stored_energy))
    data.end()
    assert population == founders + births - deaths and species_count == len({genome for genome, _ in organisms})
    assert organism_energy == sum(value for _, value in organisms)
    assert mean_energy == (organism_energy // population if population else 0)
    assert mean_assimilation == (sum(genome[0] for genome, _ in organisms) * 1000 // population if population else 0)
    assert matter == initial_nutrient + founders + sum(value * mass for value, (_, mass) in zip(initial_inventory, species))
    assert matter == nutrient + waste + population + sum(value * mass for value, (_, mass) in zip(current_inventory, species))
    assert energy == energy_baseline + input_energy == available + organism_energy + heat
    return {'world_id': world, 'tick': tick, 'state_hash': state_hash, 'population': population,
            'conserved_matter': matter, 'conserved_energy': energy,
            'scope': 'Independently parses v4 structure, tick, reported state hash, local habitat totals, '
                     'population and conservation totals. Does not recompute the simulation hash or rerun the simulation.'}


def group(path, group_id, owner, members):
    encoded = path.read_bytes()
    assert 73 <= len(encoded) <= 65_792
    assert hashlib.sha256(encoded[:-32]).digest() == encoded[-32:]
    data = Reader(encoded[:-32])
    assert (data.number('>I'), data.number('>I')) == (0x53474547, 1)
    assert data.identity() == group_id and data.identity() == owner
    count = data.number('>B')
    assert 1 <= count <= 8
    roster = [data.identity() for _ in range(count)]
    assert roster == sorted(members) and owner in roster and len(set(roster)) == len(roster)
    raw = data.take(data.count(65_536, 8))
    data.end()
    return {'file_sha256': hashlib.sha256(encoded).hexdigest(), 'ecology_sha256': hashlib.sha256(raw).hexdigest(),
            'members': roster, **ecology(raw)}


build_path = work / 'ecology-admission-build-sequence-20261125.json'
builds = json.loads(build_path.read_text())
assert builds['lifecycle'] == 'completed' and builds['passed']
gone([builds['worker_pid']])
for name, digest in builds['source_sha256'].items():
    assert sha(root / name) == digest
summary = {
    'phase': 'P5 bounded shared ecology commands and menu refresh recovery',
    'created_at': datetime.datetime.now(datetime.timezone.utc).isoformat(),
    'implementation_commit': '9a90def', 'plugin_sha256': expected[21], 'builds': {}, 'runtime': [],
    'targeted_java_tests': 17, 'node_tests': 49,
    'limits': {'global_pending': 256, 'per_actor_pending': 4, 'per_actor_burst': 8,
               'per_actor_tokens_per_second': 4, 'maximum_actors': 4096,
               'idle_seconds': 60, 'maximum_queue_seconds': 30},
    'scope': [
        'Shared local host, three non-OP offline Minecraft clients and owned Paper/Folia servers. '
        'The frozen ledger-optimization P11 reserve20 benchmark and ac1f57 arena endurance overlap this work.',
        'Shared ecology command and menu requests acquire the same per-actor gate before global scheduling. '
        'A failed mutation followed by a rejected menu refresh releases the current menu busy state.',
        'Console-only test diagnostics mix 2000 local commands and menu inspections for one actor, '
        'then verify four queued requests plus one other-member request and 1996 immediate rejections.',
        'Real client commands and two clicks in the same open Inventory are rejected while the quota is held. '
        'Another member can query, no checkpoint changes, and the same menu advances exactly one step after release.',
        'Controlled-clock tests cover queue expiry before step/roster/deletion/creation/menu work, original-tick retry, '
        'shutdown, rejected scheduling, failed persistence and throwing callbacks.',
        'Both runtime scenarios retain all earlier stale-view, membership, three-minute denied-write, '
        'four owned-process SIGKILL and inaccessible-directory deletion checks.',
        'No human, complete anti-cheat, network flood, physical power-loss, target-hardware, isolated performance or real-settlement acceptance.'
    ]
}
for jdk, digest in expected.items():
    prefix = f'ecology-admission-java{jdk}-20261125'
    data = json.loads((work / f'{prefix}.json').read_text())
    assert data['counts'] == dict(tests=481, failures=0, errors=0, skipped=0)
    assert data['plugin_sha256'] == digest == sha(work / f'ecology-admission-java{jdk}.jar')
    assert data['signing_checks'] == 28 and data['signing_exit_code'] == 0
    summary['builds'][str(jdk)] = data
    for suffix in ['.json', '-verify.log', '-signing.log']:
        copy(work / f'{prefix}{suffix}', f'java{jdk}{suffix}')
assert sha(root / 'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar') == expected[21]

state_path = work / 'ecology-admission-runtime-sequence-20261125.json'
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
    assert raw['lifecycle'] == 'completed' and raw['passed'] and not raw.get('error') and not raw.get('cleanup_error')
    assert len(raw['checks']) == 57 and all(raw['checks'].values()) and raw['plugin_sha256'] == expected[21]
    assert sha(root / 'scripts/shared_ecology_recovery_smoke.mjs') == raw['script_sha256']
    assert sha(directory / 'server.log') == raw['server_log_sha256']
    assert sha(directory / 'commands.log') == raw['command_log_sha256']
    for name, digest in raw['admission_fixture']['sources'].items():
        assert sha(root / 'scripts/fixtures/arena-input' / name) == digest
    assert sha(directory / 'plugins/SgArenaInputFixture.jar') == raw['admission_fixture']['jar_sha256']
    assert len(raw['lifecycles']) == 5 and all(record['ready'] for record in raw['lifecycles'])
    assert all(record['signal'] == 'SIGKILL' for record in raw['lifecycles'][:4])
    assert raw['lifecycles'][4]['exit_code'] == 0
    pids = gone([run['worker_pid']] + [record['pid'] for record in raw['lifecycles']])
    assert raw['requested_fault_seconds'] == 180
    fault = raw['sustained_fault']
    assert fault['attempts'] >= 20 and fault['failed_commits_logged'] >= fault['attempts']
    assert 179 <= fault['elapsed_seconds'] <= 195
    admission = raw['input_admission']
    for key, value in {'attempts': 2000, 'first_actor_pending': 4, 'total_pending_with_other_actor': 5,
                       'rejected': 1996, 'completed_after_drain': 5, 'rejected_clicks': 2}.items():
        assert admission[key] == value
    assert admission['actor_id'] == raw['players'][0] and admission['other_actor_id'] == raw['players'][1]
    assert admission['checkpoint_before'] == admission['checkpoint_after_rejections'] == raw['checkpoints']['initial']['file_sha256']
    inspected = {}
    ticks = {'initial': 0, 'first_menu_step': 1, 'before_write_fault': 2, 'recovered_step': 3,
             'before_response_reconciliation': 4, 'response_reconciled': 4, 'member_removed': 4, 'final_steps': 16}
    assert set(raw['checkpoints']) == set(ticks)
    for name, tick in ticks.items():
        members = raw['players'][:1 if name == 'member_removed' else 2]
        path = directory / 'checkpoints' / (name + '.eco')
        decoded = group(path, raw['group_id'], raw['players'][0], members)
        assert decoded['tick'] == tick
        for key, value in raw['checkpoints'][name].items():
            assert decoded[key] == value, (name, key)
        inspected[name] = decoded
        copy(path, run['kind'] + '/checkpoints/' + path.name)
    assert inspected['before_response_reconciliation']['file_sha256'] == inspected['response_reconciled']['file_sha256']
    assert inspected['member_removed']['ecology_sha256'] == inspected['response_reconciled']['ecology_sha256']
    assert len({record['conserved_matter'] for record in inspected.values()}) == 1
    assert not list((directory / 'plugins/StarGenesis/ecology-groups').iterdir())
    summary['runtime'].append({'kind': run['kind'], 'checks': len(raw['checks']), 'passed': True,
                               'owned_pids_confirmed_exited': pids, 'sustained_fault': fault,
                               'independent_checkpoint_review': inspected})
    copy(result_path, run['kind'] + '/result.json')
    for name in ['server.log', 'commands.log']:
        copy(directory / name, run['kind'] + '/' + name)
for name in ['ecology-admission-build-sequence-20261125.json', 'ecology-admission-runtime-sequence-20261125.json',
             'verify_ecology_admission_20261125.py', 'run_ecology_admission_runtime_20261125.py',
             'archive_ecology_admission_20261125.py']:
    copy(work / name, name)
copy(work / 'ecology-admission-focused-20261125.log', 'focused-java-tests.log')
copy(work / 'ecology-admission-node-20261125.log', 'node-tests.log')
copy(work / 'ecology-admission-boundaries-20261125.log', 'boundaries.log')
source_files = set(builds['source_sha256']) | set(state['source_sha256']) | {
    'stargenesis-paper/src/test/java/dev/stargenesis/paper/PlayerRequestGateTest.java',
    'stargenesis-paper/src/main/java/dev/stargenesis/paper/SharedEcologyCommands.java',
    'stargenesis-paper/src/main/java/dev/stargenesis/paper/EcologyGroupCodec.java',
    'stargenesis-sim/src/main/java/dev/stargenesis/sim/EcologyCheckpointCodec.java'}
for name in sorted(source_files):
    copy(root / name, 'source/' + name)
for source, destination in copies:
    destination.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(source, destination)
summary['files'] = {str(path.relative_to(out)): sha(path) for path in sorted(out.rglob('*')) if path.is_file()}
(out / 'manifest.json').write_text(json.dumps(summary['files'], indent=2) + '\n')
out.with_suffix('.json').write_text(json.dumps(summary, indent=2) + '\n')
print(json.dumps({'files': len(summary['files']), 'checks': [(r['kind'], r['checks']) for r in summary['runtime']]}))
