"""Independent canonical JSON, Ed25519, player-state and export provenance audit.
Run from any directory; requires Python cryptography, never a Java codec or private key.
"""
import copy
import json
import sys
from pathlib import Path
import review_design as design
from review_design import document, envelope, editor, package, laboratory, assembly, verify_clone
from review_grid import sha

ROOT = Path(__file__).resolve().parent


def body(doc):
    return {key: value for key, value in doc.items() if key != 'metadata'}


def main():
    all_records, all_exports, reports = {}, {}, {}
    kinds = sys.argv[1:] or ['paper', 'folia']
    assert kinds and len(set(kinds)) == len(kinds) and set(kinds) <= {'paper', 'folia'}
    for kind in kinds:
        folder = ROOT / kind
        result = json.loads((folder / 'result.json').read_text())
        assert result['passed'] and all(result['checks'].values()) and result['lifecycle'] == 'completed'
        assert json.loads((folder / 'ops.json').read_text()) == []
        assert sha((folder / 'runtime-script.mjs').read_bytes()) == result['script_sha256']
        for name, field in [('server.log', 'server_log_sha256'), ('commands.log', 'command_log_sha256')]:
            assert sha((folder / name).read_bytes()) == result[field]
        owner, peer = result['owners']
        publisher = json.loads((folder / 'fixtures/publisher.json').read_text())
        owner_publisher = json.loads((folder / 'fixtures/owner-publisher.json').read_text())
        assert owner_publisher['author'] == owner
        starting_hashes = design.HASHES
        sources, exports, records, fields, raw = {}, {}, {}, {}, {}
        for domain, digest in result['fixtures'].items():
            data = (folder / 'fixtures' / f'{domain}.sgdesign').read_bytes()
            assert sha(data) == digest and data == (folder / 'design-library' / f'{digest}.sgdesign').read_bytes()
            sources[domain] = package(data, publisher)
            assert sources[domain] == document((folder / 'fixtures' / f'{domain}.json').read_bytes())
        for name, meta in result['exports'].items():
            data = (folder / 'exports' / f'{name}.json').read_bytes()
            assert sha(data) == meta['sha256']
            assert data == (folder / 'design-exports' / meta['file']).read_bytes()
            doc = document(data)
            assert doc['metadata']['hash'] == meta['hash']
            assert data == json.dumps(doc, sort_keys=True, ensure_ascii=False, separators=(',', ':')).encode()
            domain, sharing = name.split('-')
            assert meta['file'] == f"{owner}-{domain}-{meta['hash']}.json"
            assert doc['metadata']['id'] == dict(value=f'author:{domain}-{sharing}')
            assert doc['metadata']['version'] == '2.0.0'
            cloneable = sharing == 'cloneable'
            assert doc['metadata']['permissions'] == dict(publicRead=cloneable, allowClone=cloneable, editors=[])
            artifact = (folder / 'exports' / f'{name}.sgdesign').read_bytes()
            digest = result['signed_exports'][name]
            assert sha(artifact) == digest and artifact == (folder / 'design-library' / f'{digest}.sgdesign').read_bytes()
            assert package(artifact, owner_publisher) == doc
            exports[name] = doc
        assert set(p.name for p in (folder / 'design-exports').iterdir()) == {v['file'] for v in result['exports'].values()}
        for name, meta in result['checkpoints'].items():
            data = (folder / 'checkpoints' / f'{name}.state').read_bytes()
            assert sha(data) == meta['sha256']
            raw[name] = data
            fields[name] = envelope(data, meta['owner'], meta['domain'])
            if meta['domain'] in ['program', 'blueprint'] and name != 'stale-fixture-program':
                records[name] = editor(fields[name], meta['owner'], meta['domain'])
        for domain in ['program', 'blueprint']:
            saved = records[f'saved-{domain}']
            verify_clone(saved['persisted'], sources[domain], owner, domain)
            assert saved['persisted'] == saved['draft'] == saved['saved']
            pending = records[f'pending-{domain}']
            assert pending['persisted'] == saved['persisted'] and pending['draft'] != saved['persisted']
            assert raw[f'pending-{domain}'] == raw[f'recovered-{domain}']
            for sharing in ['private', 'cloneable']:
                doc = exports[f'{domain}-{sharing}']
                assert body(doc) == body(saved['persisted'])
                for key in ['author', 'schemaVersion', 'source', 'dependencies']:
                    assert doc['metadata'][key] == saved['persisted']['metadata'][key]
            peer_saved = records[f'peer-saved-{domain}']
            verify_clone(peer_saved['persisted'], exports[f'{domain}-cloneable'], peer, domain)
            cloned = records[f'peer-cloned-{domain}']
            assert cloned['persisted'] == records[f'peer-initial-{domain}']['persisted']
            assert cloned['draft'] == cloned['saved'] == peer_saved['persisted']
            assert peer_saved['draft'] == peer_saved['persisted'] and not cloned['preview']
        assert next(n for n in records['pending-program']['draft']['nodes'] if n['id'] == 'sense_resource')['parameters']['field'] == 'inventory'
        assert len(records['pending-blueprint']['draft']['components']) == 3
        stale = fields['stale-fixture-program']
        original = fields['pending-program']
        assert stale['program-editor-checkpoint-v1'] == original['program-editor-checkpoint-v1']
        assert stale['program-saved-v1'] == original['program-saved-v1'].replace(b'1.0.0', b'1.0.1', 1)
        grid_hashes = {
            'owner': laboratory(fields['owner-initial-laboratory'], owner, 0),
            'peer_before': laboratory(fields['peer-initial-laboratory'], peer, 0),
            'peer_after': laboratory(fields['peer-applied-laboratory'], peer, 1)
        }
        assert assembly(fields['owner-initial-assembly'], owner, 2) == records['saved-blueprint']['persisted']
        assert assembly(fields['peer-applied-assembly'], peer, 2) == records['peer-saved-blueprint']['persisted']
        assert result['lifecycles'][0]['signal'] == 'SIGKILL' and result['lifecycles'][1]['exit_code'] == 0
        report = dict(consistent=True, signed_packages=len(sources)+len(exports), canonical_exports=len(exports),
                      player_checkpoints=len(raw), verified_design_hashes=design.HASHES-starting_hashes,
                      grid_hashes=6, wait_frames=1, assembly_counts=[2, 2],
                      saved_only_export=True, private_default=True, exact_provenance=True,
                      draft_preserved=True, owned_jvm_recovery=True,
                      stale_fixture='Only isolated saved JSON version bytes changed; content hash deliberately stale. The confirmation rejects changed bytes before decoding.',
                      laboratory_hashes=grid_hashes)
        (folder / 'independent-review.json').write_text(json.dumps(report, indent=2) + '\n')
        reports[kind], all_records[kind], all_exports[kind] = report, raw, exports
    if set(kinds) == {'paper', 'folia'}:
        assert all_records['paper'] == all_records['folia']
        assert all_exports['paper'] == all_exports['folia']
        (ROOT / 'independent-review.json').write_text(json.dumps(dict(servers=reports, corresponding_records_identical=True,
            corresponding_canonical_exports_identical=True), indent=2) + '\n')
    print(json.dumps(dict(consistent=True, checkpoints=sum(r['player_checkpoints'] for r in reports.values()),
        signed_packages=sum(r['signed_packages'] for r in reports.values()), canonical_exports=sum(r['canonical_exports'] for r in reports.values()))))


if __name__ == '__main__':
    main()
