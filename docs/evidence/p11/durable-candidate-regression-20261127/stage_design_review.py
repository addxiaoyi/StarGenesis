from pathlib import Path
import importlib.util
import json
import shutil
import sys
sys.path.insert(0, str(Path(__file__).resolve().parent / "review/design"))
import review_runtime
import review_archive

work = Path(__file__).resolve().parent
for name in sys.argv[1:]:
    mode = name.split('-')[0]
    source, target = work / name, work / 'review/design' / name
    raw = json.loads((work / (name + '.json')).read_text())
    failed_attempt = False
    assert raw['passed'] == (not failed_attempt) and raw['lifecycle'] == 'completed' and not raw.get('cleanup_error')
    assert all(raw['checks'].values()) and len(raw['checks']) == (86 if failed_attempt else 140 if mode == 'review' else 36)
    lifecycles = raw['restarts'] if mode == 'review' else raw['lifecycles']
    assert all(r['ready'] and r['exit_code'] == 0 for r in lifecycles)
    target.mkdir(parents=True)
    def copy(path, relative):
        dest = target / relative; dest.parent.mkdir(parents=True, exist_ok=True); shutil.copy2(path, dest)
    copy(work / (name + '.json'), 'result.json')
    for name in ['server.log', 'commands.log']: copy(source / name, name)
    for subtree in ['fixtures', 'plugins/StarGenesis/design-trust', 'plugins/StarGenesis/arena-review-trust',
                    'plugins/StarGenesis/arena-reviews', 'plugins/StarGenesis/published-designs', 'plugins/StarGenesis/design-library']:
        for path in (source / subtree).rglob('*'):
            if path.is_file(): copy(path, path.relative_to(source))
    assert 'allow-real-settlement: false' in (source / 'plugins/StarGenesis/config.yml').read_text()
    copy(source / 'plugins/StarGenesis/config.yml', 'config.yml')
    if failed_attempt:
        print('Preserved incomplete Paper attempt; not counted as a successful run')
    else:
        decoded = (review_runtime if mode == 'review' else review_archive).review(target, raw)
        (target / 'independent-review.json').write_text(json.dumps(decoded, indent=2) + '\n')
        print(json.dumps({'directory': target.name, 'checks': len(raw['checks']), 'independent_review': True}))
