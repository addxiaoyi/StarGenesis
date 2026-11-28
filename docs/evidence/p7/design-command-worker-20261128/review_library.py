"""Independent signed-artifact, player-copy and catalog-privacy review; no Java production codecs."""
from pathlib import Path
import base64, json, math
from review_clones import document, package, envelope, editor, verify_clone, laboratory, assembly
from review_grid import sha

base = Path(__file__).resolve().parent

def click_events(value):
    events = []
    if isinstance(value, dict):
        for key, child in value.items():
            if key in ('click_event','clickEvent'): events.append(child)
            else: events.extend(click_events(child))
    elif isinstance(value, list):
        for child in value: events.extend(click_events(child))
    return events

def event_value(event):
    return event.get('command', event.get('value'))

def review(kind):
    root = base/kind
    result = json.loads((root/'result.json').read_text()); assert result['passed'] and all(result['checks'].values())
    publisher = json.loads((root/'fixtures/publishers.json').read_text())
    key = base64.b64decode(publisher['publicKeyBase64']); fingerprint = sha(key)
    fixtures = {}; raw = {}; signatures = 0
    for item in result['fixtures']:
        name, expected = item['name'], item['artifact_hash']
        data = (root/'fixtures'/f'{name}.sgdesign').read_bytes(); assert sha(data) == expected
        doc = document((root/'fixtures'/f'{name}.json').read_bytes())
        verified = package(data, dict(author=doc['metadata']['author'], keyFingerprint=fingerprint)); assert verified == doc
        assert doc['metadata']['hash'] == item['content_hash']
        fixtures[name] = dict(hash=expected, doc=doc); signatures += 1
    assert signatures == 104
    def visible(query, label):
        if label.startswith('empty-'): return []
        kind = query['suffix'].split()[0].upper(); actor = query['actor']
        excluded = {publisher['revoked'], publisher['rotated']}
        if label in ('owner-revoked', 'owner-rotated'): excluded.add(result['owners'][0])
        selected = []
        for item in fixtures.values():
            m = item['doc']['metadata']; p = m['permissions']
            if item['doc']['kind'] != kind or m['author'] in excluded: continue
            if p['publicRead'] or actor == m['author'] or actor in p['editors']: selected.append(item)
        return sorted(selected, key=lambda i:(i['doc']['metadata']['id']['value'], tuple(-int(n) for n in i['doc']['metadata']['version'].split('.')), i['doc']['metadata']['author'], i['hash']))
    read_only_pairs = 0; row_count = 0; pages = 0
    for label, query in result['queries'].items():
        if query['before'] is not None:
            assert query['before'] == query['after']; read_only_pairs += 1
        lines = query['lines']; assert lines
        events = click_events(query['components'])
        if '设计目录 ' not in lines[0]:
            assert len(lines) == 1 and ' | artifact=' not in lines[0], label
            # Existing String-based admin permission errors are auto-linked by the server.
            # This exact error can contain only that URL, never a clone/navigation command.
            if label == 'admin-archive-stays-protected':
                assert lines == ['StarGenesis: permission denied (stargenesis.design.admin)']
                assert events == [{'action': 'open_url', 'url': 'http://stargenesis.design.admin)'}]
            else: assert not events, (label, events)
            continue
        pages += 1
        domain = query['suffix'].split()[0]
        args = query['suffix'].split(); page = int(args[2]) if len(args) == 3 else 1
        all_items = visible(query, label); count = len(all_items); total_pages = max(1, math.ceil(count / 20))
        assert lines[0] == f'{"蓝图" if domain=="blueprint" else "行为图"}设计目录 {page}/{total_pages} | 可见设计 {count}'
        chosen = all_items[(page-1)*20:page*20]; row_count += len(chosen)
        expected_lines = [lines[0]]; expected_events = []
        for item in chosen:
            m=item['doc']['metadata']; p=m['permissions']
            expected_lines.append(f'{m["id"]["value"]}@{m["version"]} | author={m["author"]} | artifact={item["hash"]} | {"公开" if p["publicRead"] else "私有"} | {"允许复制 [复制到草稿]" if p["allowClone"] else "只读"}')
            if p['allowClone']: expected_events.append(('suggest_command', f'/genesis {domain} clone {item["hash"]}'))
        if page>1: expected_lines.append('[上一页]'); expected_events.append(('run_command',f'/genesis {domain} library {page-1}'))
        if page<total_pages: expected_lines.append('[下一页]'); expected_events.append(('run_command',f'/genesis {domain} library {page+1}'))
        assert lines == expected_lines, label
        assert [(e['action'],event_value(e)) for e in events] == expected_events, (label,events)
    for name, meta in result['checkpoints'].items():
        data = (root/'checkpoints'/f'{name}.state').read_bytes(); assert sha(data) == meta['sha256']; raw[name] = data
        fields = envelope(data,meta['owner'],meta['domain'])
        if meta['domain'] in ('program','blueprint'):
            parsed=editor(fields,meta['owner'],meta['domain'])
            source = fixtures['program-042' if meta['domain']=='program' else 'blueprint-editor']['doc']
            for which in ['saved','draft','persisted']: verify_clone(parsed[which],source,meta['owner'],meta['domain'])
            assert parsed['saved']==parsed['draft']==parsed['persisted']; assert not parsed['history']
        elif meta['domain']=='laboratory': laboratory(fields,meta['owner'],1)
        elif meta['domain']=='assembly':
            doc=assembly(fields,meta['owner'],1);verify_clone(doc,fixtures['blueprint-editor']['doc'],meta['owner'],'blueprint')
        else: raise AssertionError(meta)
    assert raw['other-program-cloned-saved']==raw['other-program-after-restart']
    assert raw['editor-blueprint-cloned-saved']==raw['editor-blueprint-after-restart']
    assert len(raw)==6 and len(result['lifecycles'])==2 and all(x['exit_code']==0 for x in result['lifecycles'])
    report=dict(passed=True,signatures=signatures,checkpoints=len(raw),queries=len(result['queries']),catalog_pages=pages,visible_rows=row_count,read_only_snapshot_pairs=read_only_pairs)
    (root/'independent-review.json').write_text(json.dumps(report,indent=2)+'\n')
    return report,raw,{name:item['doc'] for name,item in fixtures.items()}

if __name__ == '__main__':
    reports={};raws={};docs={}
    for kind in ['paper','folia']: reports[kind],raws[kind],docs[kind]=review(kind)
    assert raws['paper']==raws['folia'];assert docs['paper']==docs['folia']
    print(json.dumps(dict(reviews=reports,matching_player_checkpoints=len(raws['paper']),matching_source_documents=len(docs['paper'])),indent=2))
