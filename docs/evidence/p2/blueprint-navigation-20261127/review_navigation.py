"""Independent full-space blueprint editing and signed-package review.
Run this file from any directory. Uses Python cryptography for Ed25519; no Java codecs.
Only the archived WAIT/core+frame/full-space relay and temporary draft fixtures are in scope.
"""
import copy
import json
from pathlib import Path
from cryptography.hazmat.primitives.serialization import load_der_public_key
from review_grid import Reader, sha, grid, state_hash, total

ROOT = Path(__file__).resolve().parent
HASHES = 0


def document(data):
    global HASHES
    doc = json.loads(data)
    unhashed = copy.deepcopy(doc)
    expected = unhashed['metadata'].pop('hash')
    assert sha(json.dumps(unhashed, ensure_ascii=False, sort_keys=True, separators=(',', ':')).encode()) == expected
    HASHES += 1
    return doc


def package(data, publisher):
    r = Reader(data)
    assert (r.integer(), r.number('B'), r.identity()) == (0x53474431, 1, publisher['author'])
    fingerprint = r.take(64).decode('ascii')
    key = r.take(r.number('H'))
    assert fingerprint == publisher['keyFingerprint'] == sha(key)
    encoded = r.take(r.integer())
    doc = document(encoded)
    assert doc['metadata']['author'] == publisher['author']
    statement = f"StarGenesis/DesignSignature/1\n{publisher['author']}\n{fingerprint}\n{sha(encoded)}".encode()
    load_der_public_key(key).verify(r.take(64), statement)
    r.end()
    return doc


def envelope(data, owner, domain):
    assert sha(data[:-32]) == data[-32:].hex()
    r = Reader(data[:-32])
    assert (r.integer(), r.integer(), r.identity(), r.text(True)) == (0x53475053, 1, owner, domain)
    fields = {}
    for _ in range(r.integer()):
        key = r.text(True)
        assert key not in fields
        fields[key] = r.take(r.integer())
    r.end()
    return fields


def editor(fields, owner, domain):
    r = Reader(fields[f'{domain}-editor-checkpoint-v1'])
    if domain == 'program':
        assert (r.integer(), r.integer(), r.identity()) == (0x53475031, 1, owner)
        count, parameter = r.integer(), r.integer()
        assert 0 <= parameter < 24
    else:
        assert (r.integer(), r.text()) == (0x53474531, owner)
        count = r.integer()
    assert 0 <= count <= 32
    saved, draft = document(r.text()), document(r.text())
    preview = r.text() if r.number('?') else None
    history = [document(r.text()) for _ in range(count)]
    r.end()
    persisted = document(fields[f'{domain}-saved-v1'])
    for doc in [saved, draft, persisted] + history:
        assert doc['metadata']['author'] == owner and doc['kind'] == domain.upper()
        assert doc['metadata']['permissions'] == dict(publicRead=False, allowClone=False, editors=[])
    if preview and domain == 'program':
        assert document(preview) == draft
    return dict(saved=saved, draft=draft, persisted=persisted, preview=preview, history=history)


def verify_clone(doc, source, owner, domain):
    m = doc['metadata']
    assert m['id'] == {'value': 'genesis:player/' + owner.replace('-', '')}
    assert m['source'] == f'genesis:{domain}-editor' and m['version'] == '1.0.0'
    assert m['dependencies'] == [dict(id=source['metadata']['id'], version=source['metadata']['version'], hash=source['metadata']['hash'])]
    assert {k: v for k, v in doc.items() if k != 'metadata'} == {k: v for k, v in source.items() if k != 'metadata'}


def laboratory(fields, owner, tick):
    r = Reader(fields['laboratory-checkpoint-v1'])
    assert (r.integer(), r.integer()) == (0x53475250, 1)
    baseline, current = grid(r.take(r.integer()), owner), grid(r.take(r.integer()), owner)
    assert baseline['tick'] == 0 and current['tick'] == tick and r.integer() == tick
    for t in range(tick):
        assert (r.long(), r.integer()) == (t, 1)
        assert (r.identity(), r.long(), r.text(), r.integer()) == (owner, 0, 'wait', 0)
    r.end()
    expected = copy.deepcopy(baseline)
    expected['tick'] = tick
    expected['hash'] = state_hash(expected)
    assert expected == current and total(baseline) == total(current)
    return current['hash']


def assembly(fields, owner, count):
    data = fields['blueprint-assembly-checkpoint-v1']
    assert sha(data[:-32]) == data[-32:].hex()
    r = Reader(data[:-32])
    assert (r.integer(), r.integer(), r.identity()) == (0x53474131, 1, owner)
    doc = document(r.text())
    assert r.integer() == count == len(doc['components'])
    r.end()
    return doc


def physical_summary(doc):
    parts = {c['id']: c for c in doc['components']}
    assert len(parts) == len(doc['components'])
    assert len({(c['x'], c['y'], c['z']) for c in parts.values()}) == len(parts)
    for c in parts.values():
        assert all(-16 <= c[a] <= 16 for a in ['x', 'y', 'z']) and 0 <= c['rotation'] <= 3
    catalog = {'genesis:core': (8,4,8), 'genesis:frame': (4,0,6), 'genesis:relay': (3,2,8), 'genesis:collector': (6,3,5)}
    mass = sum(catalog[c['type']][0] for c in parts.values())
    energy = sum(catalog[c['type']][1] for c in parts.values())
    pairs, graph, excessive = set(), {key: set() for key in parts}, []
    for edge in doc['connections']:
        a, b = edge['from'], edge['to']
        assert a != b and a in parts and b in parts
        pair = tuple(sorted([a,b])); assert pair not in pairs; pairs.add(pair)
        graph[a].add(b); graph[b].add(a)
        distance = sum(abs(parts[a][axis]-parts[b][axis]) for axis in ['x','y','z'])
        if distance > min(catalog[parts[a]['type']][2],catalog[parts[b]['type']][2]):excessive.append(pair)
    visited, pending = set(), [next(iter(parts))]
    while pending:
        node = pending.pop()
        if node in visited:continue
        visited.add(node);pending.extend(graph[node]-visited)
    assert visited == set(parts)
    return dict(components=len(parts), connections=len(pairs), mass=mass, energy=energy, excessive_ranges=excessive,
                valid=len(parts)<=32 and len(pairs)<=64 and mass<=256 and energy<=192 and not excessive
                and sum(c['type']=='genesis:core' for c in parts.values())==1)


def main():
    all_raw, reports = {}, {}
    for kind in ['paper', 'folia']:
        before_hashes = HASHES
        folder = ROOT / kind
        result = json.loads((folder / 'result.json').read_text())
        assert result['passed'] and result['lifecycle'] == 'completed' and all(result['checks'].values())
        assert json.loads((folder / 'ops.json').read_text()) == []
        assert sha((folder / 'runtime-script.mjs').read_bytes()) == result['script_sha256']
        for name, key in [('server.log', 'server_log_sha256'), ('commands.log', 'command_log_sha256')]:
            assert sha((folder / name).read_bytes()) == result[key]
        publisher = json.loads((folder / 'fixtures/publisher.json').read_text())
        sources = {}
        for name, digest in result['fixtures'].items():
            data = (folder / 'fixtures' / f'{name}.sgdesign').read_bytes()
            assert sha(data) == digest
            assert (folder / 'design-library' / f'{digest}.sgdesign').read_bytes() == data
            sources[name] = package(data, publisher)
            assert sources[name] == document((folder / 'fixtures' / f'{name}.json').read_bytes())
        owner = result['owners'][0]
        records, raw, fields = {}, {}, {}
        for name, meta in result['checkpoints'].items():
            data = (folder / 'checkpoints' / f'{name}.state').read_bytes()
            assert sha(data) == meta['sha256'] and meta['owner'] == owner
            raw[name] = data
            fields[name] = envelope(data, owner, meta['domain'])
            if meta['domain'] in ['program', 'blueprint']:
                records[name] = editor(fields[name], owner, meta['domain'])
        for domain in ['program', 'blueprint']:
            initial, cloned, saved = (records[f'{stage}-{domain}'] for stage in ['initial', 'cloned', 'saved'])
            assert initial['saved'] == initial['draft'] == initial['persisted']
            assert cloned['persisted'] == initial['persisted']
            assert cloned['draft'] == cloned['saved'] and not cloned['preview'] and not cloned['history']
            verify_clone(cloned['draft'], sources[domain], owner, domain)
            assert saved['persisted'] == saved['draft'] == cloned['draft'] and not saved['history'] and not saved['preview']
        assert raw['cloned-program'] == raw['recovered-program']
        assert raw['saved-blueprint'] == raw['recovered-blueprint']
        stale = records['stale-program']
        assert stale['persisted'] == records['initial-program']['persisted'] and len(stale['history']) == 1
        assert stale['draft']['nodes'][0]['parameters']['field'] == 'inventory'
        lab = {name: laboratory(fields[name], owner, tick) for name, tick in [('initial-laboratory', 0), ('applied-laboratory', 1)]}
        assert assembly(fields['initial-assembly'], owner, 1) == records['initial-blueprint']['persisted']
        assert assembly(fields['applied-assembly'], owner, 2) == records['saved-blueprint']['persisted']
        assert result['blueprint_navigation']
        assert len(result['lifecycles']) == 3 and all(l['signal'] == 'SIGKILL' for l in result['lifecycles'][:-1])
        assert result['lifecycles'][-1]['exit_code'] == 0
        original = records['navigation-cloned']
        verify_clone(original['draft'], sources['wide-blueprint'], owner, 'blueprint')
        assert len(original['draft']['components']) == 13
        assert original['persisted'] == records['saved-blueprint']['persisted']
        assert not original['history'] and not original['preview']
        edited = records['navigation-edited']
        moved = copy.deepcopy(original['draft'])
        end = next(c for c in moved['components'] if c['id'] == 'relay_12')
        end['z'], end['rotation'] = 15, 1
        moved['metadata']['hash'] = edited['draft']['metadata']['hash']
        assert edited['draft'] == moved and len(edited['history']) == 2 and edited['preview'] is None
        assert edited['persisted'] == original['persisted']
        committed = records['navigation-saved']
        assert committed['persisted'] == committed['saved'] == committed['draft'] == edited['draft']
        assert not committed['history'] and not committed['preview']
        assert assembly(fields['navigation-assembly'], owner, 13) == committed['persisted']
        assert physical_summary(committed['persisted'])['valid']
        assert physical_summary(original['draft'])['valid']
        paged = records['navigation-paged-draft']
        assert len(paged['draft']['components']) == 48 and len(paged['history']) == 32
        assert paged['persisted'] == committed['persisted'] and paged['saved'] == committed['saved']
        assert sum(c['id'].startswith('module_') for c in paged['draft']['components']) == 35
        assert set((c['x'], c['y'], c['z']) for c in paged['draft']['components'] if c['id'].startswith('module_')) == set((x, y, 0) for x in range(-3, 4) for y in range(-2, 3))
        assert not physical_summary(paged['draft'])['valid']
        assert 'Component budget exceeded' in (folder / 'commands.log').read_text()
        assert raw['navigation-before-crash'] == raw['navigation-recovered']
        pending = records['navigation-before-crash']
        assert len(pending['history']) == 1 and pending['persisted'] == committed['persisted']
        assert pending['saved'] == original['saved']
        undone = records['navigation-undone']
        assert undone['draft'] == original['draft'] and not undone['history']
        assert undone['persisted'] == committed['persisted']
        views = result['views']
        assert 'relay_12' in views['navigation-list'][12] and '16, 16, 16' in views['navigation-list'][12]
        assert '2/2' in views['navigation-page-two'][53] and 'relay_12' in views['navigation-page-two'][2]
        report = dict(consistent=True, signed_packages=len(sources), player_checkpoints=len(raw),
                      verified_design_hashes=HASHES-before_hashes, grid_hashes=4, wait_frames=1,
                      saved_preserved_until_explicit_save=True, exact_provenance=True, private_acl=True,
                      confirmed_draft_recovered=True, assembly_counts=[1, 2, 13], lab_hashes=lab,
                      complete_coordinate_space=True, edited_end_component=[16,16,15,1],
                      temporary_draft_components=48, saved_budget_still_enforced=True, undo_history_cap=32,
                      saved_physics=physical_summary(committed['persisted']), draft_physics=physical_summary(paged['draft']))
        (folder / 'independent-review.json').write_text(json.dumps(report, indent=2) + '\n')
        reports[kind], all_raw[kind] = report, raw
    assert all_raw['paper'] == all_raw['folia']
    print(json.dumps(dict(consistent=True, paper_folia_bytes_equal=True, servers=reports)))


if __name__ == '__main__':
    main()
