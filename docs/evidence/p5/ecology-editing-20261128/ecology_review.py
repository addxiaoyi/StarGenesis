"""Independent v4 ecology record, state-hash and conservation review; no Java runtime."""
from pathlib import Path
import hashlib
import json
import re
import struct
import uuid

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
    settings_prefix = encoded[8:data.offset]
    species_start = data.offset
    species = []
    for _ in range(data.count(64)):
        species.append((data.text(128), data.number('>q')))
    assert len({name for name, _ in species}) == len(species)
    assert all(mass > 0 for _, mass in species)
    species_bytes = encoded[species_start:data.offset]
    reactions = []
    for _ in range(data.count(48)):
        reaction_id, firings = data.text(128), data.number('>i')
        assert firings > 0
        sides = []
        for _side in range(2):
            indices = set(); side = []
            for _entry in range(data.count(16, 1)):
                index, count = data.number('>B'), data.number('>i')
                assert 0 <= index < len(species) and index not in indices and count > 0
                indices.add(index); side.append((species[index][0], count))
            assert side == sorted(side)
            sides.append(side)
        reactions.append((reaction_id, firings, sides))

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
    organism_bytes_start = data.offset
    assert data.count(maximum_population) == population
    organisms = []
    details = []
    previous_id = -1
    for _ in range(population):
        identity = data.number('>q')
        genome = tuple(data.number('>i') for _ in range(4))
        age, stored_energy, cell = data.number('>q'), data.number('>q'), data.number('>i')
        assert previous_id < identity and 0 <= age < genome[2] and stored_energy >= 0 and 0 <= cell < 64
        previous_id = identity
        organisms.append((genome, stored_energy))
        details.append({"id":identity,"genome":list(genome),"age":age,"energy":stored_energy,"cell":cell})
    data.end()
    assert population == founders + births - deaths and species_count == len({genome for genome, _ in organisms})
    assert organism_energy == sum(value for _, value in organisms)
    assert mean_energy == (organism_energy // population if population else 0)
    assert mean_assimilation == (sum(genome[0] for genome, _ in organisms) * 1000 // population if population else 0)
    assert matter == initial_nutrient + founders + sum(value * mass for value, (_, mass) in zip(initial_inventory, species))
    assert matter == nutrient + waste + population + sum(value * mass for value, (_, mass) in zip(current_inventory, species))
    assert energy == energy_baseline + input_energy == available + organism_energy + heat
    def number(fmt, value): return struct.pack(fmt, value)
    def text(value):
        raw = value.encode('utf-8'); return number('>i', len(raw)) + raw
    def inventory_bytes(values):
        return number('>i', len(values)) + b''.join(text(name) + number('>q', value)
                for (name, _), value in zip(species, values))
    state = bytearray(text('ecology/4') + settings_prefix + species_bytes)
    state += number('>i', len(reactions))
    for name, firings, sides in reactions:
        state += text(name) + number('>i', firings)
        for side in sides:
            state += number('>i', len(side))
            for name, count in side: state += text(name) + number('>i', count)
    state += inventory_bytes(initial_inventory)
    state += struct.pack('>qqq', tick, nutrient, waste) + inventory_bytes(current_inventory)
    state += number('>i', len(cells))
    for food, discarded in cells: state += struct.pack('>qq', food, discarded)
    for value in [energy_baseline, available, input_energy, heat, founders + births,
                  births, deaths, consumed, decomposed]: state += number('>q', value)
    state += encoded[organism_bytes_start:]
    assert hashlib.sha256(state).hexdigest() == state_hash
    return {'world_id': world, 'seed': seed, 'tick': tick, 'state_hash': state_hash, 'population': population,
            'conserved_matter': matter, 'conserved_energy': energy,
            'founders': founders, 'births': births, 'deaths': deaths, 'nutrient': nutrient, 'waste': waste,
            'energy_baseline': energy_baseline, 'available_energy': available, 'energy_input': input_energy,
            'organism_energy': organism_energy, 'heat': heat, 'food_consumed':consumed, 'decomposed':decomposed,
            'organisms':details, 'cells':cells, 'species':species,
            'initial_inventory':initial_inventory, 'inventory':current_inventory,
            'state_hash_independently_verified': True,
            'scope': 'Independently parses v4 structure, recomputes ecology/4 state hash, and checks '
                     'local habitat, population, matter and energy totals. Does not rerun the simulation.'}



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
    decoded = ecology(raw)
    identity = uuid.UUID(group_id).int; seed = (identity >> 64) ^ (identity & ((1 << 64) - 1))
    if seed >= 1 << 63: seed -= 1 << 64
    assert decoded['seed'] == seed
    assert decoded['world_id'] == 'eco-shared-' + group_id.replace('-', '')
    return {'file_sha256': hashlib.sha256(encoded).hexdigest(), 'ecology_sha256': hashlib.sha256(raw).hexdigest(),
            'members': roster, **decoded}




def review(directory, raw):
    directory = Path(directory)
    ticks = {'initial': 0, 'storage_after_live_faults': 0, 'storage_after_startup_faults': 0,
             'first_menu_step': 1, 'before_write_fault': 2, 'recovered_step': 3,
             'before_response_reconciliation': 4, 'response_reconciled': 4, 'member_removed': 4, 'final_steps': 16}
    assert set(raw['checkpoints']) == set(ticks)
    inspected = {}
    for name, tick in ticks.items():
        members = raw['players'][:1 if name == 'member_removed' else 2]
        decoded = group(directory / 'checkpoints' / (name + '.eco'), raw['group_id'], raw['players'][0], members)
        assert decoded['tick'] == tick
        for key, value in raw['checkpoints'][name].items(): assert decoded[key] == value, (name, key)
        inspected[name] = decoded
    for name in ['storage_after_live_faults', 'storage_after_startup_faults']:
        assert inspected[name]['file_sha256'] == inspected['initial']['file_sha256']
    assert inspected['before_response_reconciliation']['file_sha256'] == inspected['response_reconciled']['file_sha256']
    assert inspected['member_removed']['ecology_sha256'] == inspected['response_reconciled']['ecology_sha256']
    assert len({record['conserved_matter'] for record in inspected.values()}) == 1
    assert not list((directory / 'plugins/StarGenesis/ecology-groups').glob('*.eco'))
    return {'checkpoints': inspected, 'count': len(inspected), 'final_archive_empty': True,
            'all_state_hashes_independently_verified': True}
