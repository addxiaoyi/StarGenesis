"""Independent signed fixture, full graph, menu-page and durable checkpoint review."""
import copy
import json
import sys
from pathlib import Path
import review_design as design
from review_design import document, envelope, editor, package, laboratory, verify_clone
from review_grid import sha
ROOT = Path(__file__).resolve().parent


def body(doc): return {k: v for k, v in doc.items() if k != 'metadata'}


def main():
    kinds = sys.argv[1:] or ['paper', 'folia']
    assert kinds and len(set(kinds)) == len(kinds) and set(kinds) <= {'paper', 'folia'}
    reports, all_raw, all_exports = {}, {}, {}
    for kind in kinds:
        folder = ROOT / kind; result = json.loads((folder / 'result.json').read_text())
        assert result['passed'] and result['lifecycle'] == 'completed' and all(result['checks'].values())
        assert result['instruction_budget'] == 256 and json.loads((folder / 'ops.json').read_text()) == []
        assert sha((folder / 'runtime-script.mjs').read_bytes()) == result['script_sha256']
        for file, field in [('server.log', 'server_log_sha256'), ('commands.log', 'command_log_sha256')]:
            assert sha((folder / file).read_bytes()) == result[field]
        initial_hashes = design.HASHES
        publisher = json.loads((folder / 'fixtures/publisher.json').read_text())
        sources = {}
        for name, digest in result['fixtures'].items():
            data = (folder / 'fixtures' / f'{name}.sgdesign').read_bytes()
            assert sha(data) == digest and data == (folder / 'design-library' / f'{digest}.sgdesign').read_bytes()
            sources[name] = package(data, publisher)
            assert sources[name] == document((folder / 'fixtures' / f'{name}.json').read_bytes())
        source = sources['full']; assert len(source['nodes']) == 254 and source['maxInstructionsPerStep'] == 256
        assert sources['over-budget']['maxInstructionsPerStep'] == 257
        owner, peer = result['owners']; fields, records, raw = {}, {}, {}
        for name, meta in result['checkpoints'].items():
            data = (folder / 'checkpoints' / f'{name}.state').read_bytes()
            assert sha(data) == meta['sha256']; raw[name] = data
            fields[name] = envelope(data, meta['owner'], meta['domain'])
            if meta['domain'] == 'program':
                assert len(fields[name]['program-editor-checkpoint-v1']) <= 1_048_576
                records[name] = editor(fields[name], meta['owner'], 'program')
        cloned = records['cloned-program']
        verify_clone(cloned['draft'], source, owner, 'program')
        assert cloned['persisted'] == records['initial-program']['persisted']
        assert not cloned['preview'] and not cloned['history']
        assert records['preview-program']['preview'] and records['preview-program']['draft'] == cloned['draft']
        assert records['source-saved-program']['persisted'] == cloned['draft']
        viewed = []
        for page in range(7):
            slots = result['views'][f'page-{page + 1}']
            assert f'节点页 {page + 1}/7' in slots[43]
            viewed.extend(s.split(' · ')[0] for s in slots[:42] if ' · ' in s)
        assert viewed == [n['id'] for n in source['nodes']]
        expected = copy.deepcopy(body(source))
        expected['nodes'].append(dict(id='node_1', operation='ADD', inputType='INTEGER', outputType='INTEGER', parameters={}))
        expected['edges'] = [dict(from_='n000', to='node_1'), dict(from_='n210', to='node_1')]
        expected['edges'] = [{'from': e['from_'], 'to': e['to']} for e in expected['edges']]
        assert body(records['cross-page-program']['draft']) == expected
        expected['nodes'].append(dict(id='node_2', operation='ABS', inputType='INTEGER', outputType='INTEGER', parameters={}))
        expected['edges'].append({'from': 'node_1', 'to': 'node_2'})
        full = records['full-program']['draft']; assert body(full) == expected
        for name in ['saved-program', 'restored-program']:
            assert records[name]['draft'] == records[name]['persisted'] == full
        removed = records['removed-program']['draft']
        assert [n['id'] for n in removed['nodes']] == [f'n{i:03d}' for i in range(1, 253)] and not removed['edges']
        pending = records['pending-program']
        assert pending['persisted'] == full and pending['history'] == [full]
        changed = copy.deepcopy(expected); changed['nodes'][210]['parameters']['value'] = '999'
        assert body(pending['draft']) == changed
        assert raw['pending-program'] == raw['recovered-program']
        assert not records['restored-program']['history']
        grid_hashes = [laboratory(fields['initial-laboratory'], owner, 0), laboratory(fields['applied-laboratory'], owner, 1)]
        view = result['views']['full-debug']; assert '已执行 256/256' in view[51]
        assert 'node_1' in view[28] and 'value=212' in view[28]
        assert 'node_2' in view[29] and 'value=212' in view[29]
        exported_raw = (folder / 'full-export.json').read_bytes(); exported = document(exported_raw)
        assert sha(exported_raw) == result['export_sha256']
        assert exported_raw == (folder / 'design-exports' / result['export_file']).read_bytes()
        assert body(exported) == expected and exported['metadata']['author'] == owner
        assert exported['metadata']['id'] == dict(value='author:full') and exported['metadata']['version'] == '2.0.0'
        assert exported['metadata']['dependencies'] == full['metadata']['dependencies']
        assert exported['metadata']['permissions'] == dict(publicRead=True, allowClone=True, editors=[])
        assert result['lifecycles'][0]['signal'] == 'SIGKILL' and result['lifecycles'][1]['exit_code'] == 0
        report = dict(consistent=True, signed_packages=2, player_checkpoints=len(raw), verified_design_hashes=design.HASHES-initial_hashes,
                      grid_hashes=4, wait_frames=1, menu_pages=7, viewed_nodes=254, saved_nodes=256, saved_edges=3,
                      ordered_cross_page_inputs=['n000', 'n210'], arithmetic_result=212,
                      saved_preserved_during_edit=True, recovered_undo=True, canonical_exports=1, laboratory_hashes=grid_hashes)
        (folder / 'independent-review.json').write_text(json.dumps(report, indent=2)+'\n')
        reports[kind], all_raw[kind], all_exports[kind] = report, raw, exported_raw
    if set(kinds) == {'paper', 'folia'}:
        assert all_raw['paper'] == all_raw['folia'] and all_exports['paper'] == all_exports['folia']
        (ROOT / 'independent-review.json').write_text(json.dumps(dict(servers=reports, corresponding_records_identical=True,
            corresponding_exports_identical=True), indent=2)+'\n')
    print(json.dumps(dict(consistent=True, player_checkpoints=sum(r['player_checkpoints'] for r in reports.values()),
                         signed_packages=2*len(kinds), menu_pages=7*len(kinds))))

if __name__ == '__main__': main()
