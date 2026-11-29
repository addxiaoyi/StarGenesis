"""Offline checks of six-domain menu transactions, independently from the Node driver."""
import hashlib
import json
from pathlib import Path
import uuid

import ecology_review as ecology
import protocol_review as protocol
import review_editors as editors
import review_replays as replay

DOMAINS = ['program', 'blueprint', 'laboratory', 'ecology', 'arena', 'protocol-chips']
sha = lambda raw: hashlib.sha256(raw).hexdigest()


def identity(name):
    return str(uuid.UUID(bytes=hashlib.md5(('OfflinePlayer:' + name).encode()).digest(), version=3))


def decode(raw, owner, domain):
    actual_owner, actual_domain, fields = protocol.record(raw)
    assert (actual_owner, actual_domain) == (owner, domain)
    if domain in ['program', 'blueprint', 'arena']:
        r = editors.Reader(fields[domain + '-editor-checkpoint-v1'])
        assert r.number() == {'program': 0x53475031, 'blueprint': 0x53474531, 'arena': 0x53474131}[domain]
        if domain == 'blueprint':
            assert r.text() == owner
        else:
            assert r.number() == 1 and r.identity() == owner
        count = r.number()
        assert count == 0
        if domain == 'program':
            assert 0 <= r.number() < 24
        saved, draft = editors.document(r.text()), editors.document(r.text())
        assert r.number('B') == 0
        r.end()
        saved_field = 'arena-ruleset-saved-v1' if domain == 'arena' else domain + '-saved-v1'
        assert set(fields) == {domain + '-editor-checkpoint-v1', saved_field}
        assert saved == draft == editors.document(fields[saved_field])
        assert saved['metadata']['author'] == owner
        assert saved['kind'] == ('ARENA_RULESET' if domain == 'arena' else domain.upper())
        return saved
    if domain == 'laboratory':
        return replay.replay(raw, owner)
    if domain == 'ecology':
        assert set(fields) == {'ecosystem-checkpoint-v4'}
        value = ecology.ecology(fields['ecosystem-checkpoint-v4'])
        assert value['world_id'] == 'eco-' + owner.replace('-', '')
        return value
    value = protocol.checkpoint(raw)
    assert value['unlocked'] == ['genesis:protocol']
    return value


def audit(directory, workload):
    directory = Path(directory)
    owners = [identity('SgPersonal' + str(number)) for number in range(1, 5)]
    assert workload['owners'] == owners and workload['prepared_records'] == 24
    assert workload['journal'] == 'personal-transactions.jsonl' and workload['checkpoints'] == 'personal-checkpoints'
    journal = (directory / workload['journal']).read_bytes()
    assert sha(journal) == workload['journal_sha256']
    rows = [json.loads(line) for line in journal.splitlines()]
    states, latest, counts, initials = {}, {}, {}, {}
    visited, latencies, domain_counts, final_rows, round_actors = set(), [], dict.fromkeys(DOMAINS, 0), [], {}

    def read(info, owner, domain):
        digest = info['sha256']
        assert len(digest) == 64 and all(c in '0123456789abcdef' for c in digest)
        path = directory / workload['checkpoints'] / (digest + '.state')
        raw = path.read_bytes()
        assert info == dict(sha256=sha(raw), bytes=len(raw))
        visited.add(path.name)
        return decode(raw, owner, domain)

    for row in rows:
        owner, domain = row['owner'], row['domain']
        assert owner in owners and domain in DOMAINS
        key = owner, domain
        if row['stage'] == 'initial':
            assert key not in states and not latencies and not final_rows
            states[key] = read(row['record'], owner, domain)
            latest[key] = row['record']; counts[key] = 0; initials[key] = states[key]
            if domain == 'program':
                assert next(node for node in states[key]['nodes'] if node['id'] == 'node_1')['parameters']['value'] == '1'
            elif domain == 'blueprint':
                assert next(c for c in states[key]['components'] if c['type'] == 'genesis:core')['rotation'] == 0
            elif domain == 'arena':
                assert states[key]['metadata']['version'] == '1.0.0'
            elif domain in ['laboratory', 'ecology']:
                assert states[key]['tick'] == 0
            else:
                assert states[key]['equipped'] == 'genesis:protocol'
        elif row['stage'] == 'transaction':
            assert len(states) == 24 and not final_rows
            actor, round_number = row['actor'], row['round']
            assert type(actor) is int and 0 <= actor < 4 and owners[actor] == owner
            assert type(round_number) is int and 0 <= round_number < workload['rounds']
            assert DOMAINS[(round_number + actor) % 6] == domain
            actors = round_actors.setdefault(round_number, set()); assert actor not in actors; actors.add(actor)
            assert row['ordinal'] == counts[key] + 1 and row['before'] == latest[key]
            assert row['before']['sha256'] != row['after']['sha256']
            before, after = states[key], read(row['after'], owner, domain)
            ordinal, view = row['ordinal'], row['view']
            assert isinstance(view, list) and len(view) == (27 if domain in ['arena', 'protocol-chips'] else 54)
            assert all(isinstance(v, str) for v in view)
            assert row['reset'] is False
            if domain == 'program':
                expected = dict(value=ordinal + 1)
                node = next(node for node in after['nodes'] if node['id'] == 'node_1')
                assert node['parameters'] == dict(value=str(ordinal + 1))
                assert f'value={ordinal + 1}' + '}' in view[2]
            elif domain == 'blueprint':
                expected = dict(rotation=ordinal % 4)
                component = next(c for c in after['components'] if c['type'] == 'genesis:core')
                assert component['rotation'] == ordinal % 4
                assert '没有可撤销编辑' in view[51]
            elif domain == 'arena':
                expected = dict(version=f'1.0.{ordinal}')
                assert after['metadata']['version'] == expected['version']
                assert f"当前 {expected['version']}" in view[21]
            elif domain == 'laboratory':
                expected = dict(tick=ordinal)
                assert after['tick'] == before['tick'] + 1 == ordinal
                assert all(frame['actions'] == ['wait'] for frame in after['frames'])
                assert after['total_resources'] == before['total_resources']
                assert f'逻辑 tick {ordinal}位置' in view[52]
            elif domain == 'ecology':
                expected = dict(tick=ordinal)
                assert after['tick'] == before['tick'] + 1 == ordinal
                assert after['conserved_matter'] == before['conserved_matter']
                assert after['energy_baseline'] == before['energy_baseline']
                assert view[0].startswith(f'生态步 {ordinal}\n')
            else:
                expected = dict(equipped=ordinal % 2 == 0)
                assert after['equipped'] == ('genesis:protocol' if expected['equipped'] else '')
                assert after['equipped'] != before['equipped']
                assert view[15].startswith('卸下芯片\n' if expected['equipped'] else '装备芯片\n')
            assert row['expected'] == expected
            assert type(row['latency_ms']) in [int, float] and 0 < row['latency_ms'] < 60_000
            latencies.append(row['latency_ms']); domain_counts[domain] += 1
            states[key] = after; latest[key] = row['after']; counts[key] += 1
        else:
            assert row['stage'] == 'final' and len(states) == 24
            assert row['transactions'] == counts[key] and row['record'] == latest[key]
            assert key not in {(x['owner'], x['domain']) for x in final_rows}
            assert read(row['record'], owner, domain) == states[key]
            final_rows.append(row)
    assert len(final_rows) == 24 and final_rows == workload['final_records']
    assert len(latencies) == workload['transactions'] == workload['rounds'] * 4
    assert sorted(round_actors) == list(range(workload['rounds']))
    assert all(actors == {0, 1, 2, 3} for actors in round_actors.values())
    assert domain_counts == workload['domains']
    assert {path.name for path in (directory / workload['checkpoints']).iterdir()} == visited
    final_paths = list((directory / 'plugins/StarGenesis/player-state').glob('*/*.state'))
    assert {(path.parent.name, path.stem) for path in final_paths} == set(states)
    for path in final_paths:
        raw = path.read_bytes(); key = path.parent.name, path.stem
        assert latest[key] == dict(sha256=sha(raw), bytes=len(raw))
        assert decode(raw, *key) == states[key]
    return dict(transactions=len(latencies), rounds=workload['rounds'], domains=domain_counts,
                owners=owners, checkpoints=len(visited), final_records=len(final_rows),
                record_bytes=sum(row['after']['bytes'] for row in rows if row['stage'] == 'transaction'),
                latency_ms=latencies, final_hashes={owner + '/' + domain: latest[owner, domain]['sha256']
                                                 for owner, domain in states},
                scope='Independent persisted-record, hash, UI and transaction-chain audit. Lab frames replayed; '
                      'ecology hashes and conservation checked, not a second ecology engine.')


if __name__ == '__main__':
    import sys
    result = json.loads(Path(sys.argv[1]).read_text())
    report = audit(sys.argv[2], result['workload'])
    report.pop('latency_ms')
    print(json.dumps(report, ensure_ascii=False, indent=2))
