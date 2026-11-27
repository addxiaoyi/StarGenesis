"""Independently decode the benchmark's final idle factory and four-player roster.

This fixed workload has no orders, transfers or station jobs. The decoder verifies
its entire expected state and canonical hash; it is not a general factory replay.
Binary layout references: FactoryCheckpointCodec/FactoryWorld and
FactoryOrganizationCodec at production source f1fc750. Python stdlib only.
"""
from pathlib import Path
import hashlib
import json
import struct
import sys
import uuid


def sha(data):
    return hashlib.sha256(data).hexdigest()


class Reader:
    def __init__(self, data):
        self.data, self.offset = data, 0

    def take(self, size):
        assert 0 <= size <= len(self.data) - self.offset
        result = self.data[self.offset:self.offset + size]
        self.offset += size
        return result

    def number(self, format):
        return struct.unpack(format, self.take(struct.calcsize(format)))[0]

    def text(self, maximum=128):
        count = self.number('>i')
        assert 1 <= count <= maximum
        return self.take(count).decode('utf-8')

    def end(self):
        assert self.offset == len(self.data)


def text(value):
    encoded = value.encode('utf-8')
    return struct.pack('>i', len(encoded)) + encoded


def identities(kind):
    assert kind in ('paper', 'folia')
    prefix = 'SgBenchP' if kind == 'paper' else 'SgBenchF'
    return [str(uuid.UUID(bytes=hashlib.md5(('OfflinePlayer:' + prefix + str(i)).encode()).digest(), version=3))
            for i in range(1, 5)]


def expected_balances(members):
    result = {'player:' + member.replace('-', ''):
              {'factory:component': 24, 'factory:ore': 8, 'factory:polymer': 16}
              for member in members}
    result['factory:treasury'] = {'factory:credit': 1000}
    return result


def canonical_state(members, tick, balances):
    result = text('factory-main') + struct.pack('>qqqii', 72000, 24, 1000, 64, 4)
    result += b''.join(text(member) for member in sorted(members))
    result += struct.pack('>qiii', tick, 1500000000, 0, len(balances))
    for account, resources in sorted(balances.items()):
        result += text(account) + struct.pack('>i', len(resources))
        for resource, amount in sorted(resources.items()):
            result += text(resource) + struct.pack('>q', amount)
    # Ledger capacity, attempts, bids, seeded flag, jobs, production actions.
    return result + struct.pack('>iiiBii', 4096, 0, 0, 1, 0, 0)


def factory(encoded, kind):
    assert 8 <= len(encoded) <= 2097152
    reader = Reader(encoded)
    assert (reader.number('>i'), reader.number('>i')) == (0x53474643, 2)
    assert reader.text() == 'factory-main'
    assert [reader.number('>q') for _ in range(3)] == [72000, 24, 1000]
    assert [reader.number('>i') for _ in range(2)] == [64, 4]
    members = [reader.text() for _ in range(4)]
    assert members == sorted(identities(kind))
    tick = reader.number('>q')
    assert tick == 72000
    assert [reader.number('>i') for _ in range(3)] == [1500000000, 0, 5]
    balances = {}
    for _ in range(5):
        account = reader.text()
        assert account not in balances
        count = reader.number('>i')
        assert 1 <= count <= 3
        resources = {}
        for _ in range(count):
            resource, amount = reader.text(), reader.number('>q')
            assert resource not in resources and amount >= 0
            resources[resource] = amount
        assert list(resources) == sorted(resources)
        balances[account] = resources
    assert list(balances) == sorted(balances)
    assert balances == expected_balances(members)
    assert [reader.number('>i') for _ in range(3)] == [4096, 0, 0]
    assert reader.number('>B') == 1
    assert [reader.number('>i') for _ in range(2)] == [0, 0]
    canonical = canonical_state(members, tick, balances)
    assert encoded[8:reader.offset] == canonical
    assert reader.number('>q') == tick
    digest = reader.text(64)
    reader.end()
    assert digest == sha(canonical)
    return {'sha256': sha(encoded), 'tick': tick, 'state_hash': digest,
            'members': members, 'balances': balances, 'orders': 0, 'jobs': 0,
            'ledger_attempts': 0, 'bid_actions': 0, 'production_actions': 0,
            'total_credits': 1000, 'total_material_mass': 224}


def roster(encoded, kind):
    assert 44 <= len(encoded) <= 512 and sha(encoded[:-32]) == encoded[-32:].hex()
    reader = Reader(encoded[:-32])
    assert [reader.number('>i') for _ in range(2)] == [0x53474f52, 1]
    name = reader.text(32)
    assert name == 'p11_' + kind
    owner = str(uuid.UUID(bytes=reader.take(16)))
    expected = identities(kind)
    assert owner == expected[0]
    assert reader.number('>i') == 4
    members = [str(uuid.UUID(bytes=reader.take(16))) for _ in range(4)]
    reader.end()
    # Java UUID compares its most/least significant halves as signed longs.
    assert members == sorted(expected, key=lambda value: struct.unpack('>qq', uuid.UUID(value).bytes))
    return {'sha256': sha(encoded), 'name': name, 'owner': owner, 'members': members}


def review(factory_path, roster_path, kind):
    return {'consistent': True, 'kind': kind,
            'factory': factory(Path(factory_path).read_bytes(), kind),
            'organization': roster(Path(roster_path).read_bytes(), kind),
            'scope': 'Final persisted idle-factory state only: four fixed offline members, 72000 ticks, unchanged initial balances, no orders or station activity. No intermediate-state replay or human acceptance.'}


if __name__ == '__main__':
    print(json.dumps(review(*sys.argv[1:]), indent=2))
