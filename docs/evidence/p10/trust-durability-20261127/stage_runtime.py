from pathlib import Path
import hashlib
import json
import shutil
import sys
import review_crypto

work = Path(__file__).resolve().parent
for kind in sys.argv[1:]:
    name = 'trust-' + kind + '-01'
    source, target = work / name, work / 'review' / name
    raw = json.loads((work / (name + '.json')).read_text())
    assert raw['passed'] and raw['lifecycle'] == 'completed' and not raw.get('error') and not raw.get('cleanup_error')
    assert len(raw['checks']) == 63 and all(raw['checks'].values())
    assert len(raw['restarts']) == 3 and all(r['ready'] and r['exit_code'] == 0 for r in raw['restarts'])
    target.mkdir(parents=True)
    def copy(path, relative):
        dest = target / relative
        dest.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(path, dest)
    copy(work / (name + '.json'), 'result.json')
    for name in ['server.log', 'commands.log']:
        copy(source / name, name)
    for subtree in ['fixtures', 'plugins/StarGenesis/design-trust', 'plugins/StarGenesis/arena-review-trust',
                    'plugins/StarGenesis/arena-reviews', 'plugins/StarGenesis/published-designs']:
        for path in (source / subtree).rglob('*'):
            if path.is_file(): copy(path, path.relative_to(source))
    config = (source / 'plugins/StarGenesis/config.yml').read_text()
    assert 'allow-real-settlement: false' in config
    # This standalone server uses no relay credentials; only the default disabled integrations.
    copy(source / 'plugins/StarGenesis/config.yml', 'config.yml')
    decoded = review_crypto.review(target, raw)
    (target / 'independent-review.json').write_text(json.dumps(decoded, indent=2) + '\n')
    print(json.dumps({'kind': kind, 'checks': len(raw['checks']), 'public_key_snapshots': decoded['trust_snapshot_count'],
                      'decisions': len(decoded['signed_decisions']), 'artifacts': len(decoded['signed_artifacts'])}))
