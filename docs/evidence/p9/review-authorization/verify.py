from pathlib import Path
import hashlib
import json
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile

root = Path(__file__).resolve().parents[2]
folder = root / 'docs/evidence/p9/review-authorization'
def read(path): return json.loads(path.read_text(encoding='utf-8-sig'))
def sha(data): return hashlib.sha256(data).hexdigest()

manifest = read(folder / 'manifest.json')['files']
assert {p.relative_to(folder).as_posix() for p in folder.rglob('*') if p.is_file()} == set(manifest) | {'manifest.json'}
for name, row in manifest.items():
    data = (folder / name).read_bytes()
    assert len(data) == row['bytes'] and sha(data) == row['sha256'], name
summary = read(folder / 'summary.json')
assert summary['unitChecksPassed'] and not summary['phaseGatesPassed'] and summary['newTests'] == 25
for version, row in summary['java'].items():
    result = read(folder / row['result'])
    assert result['passed'] and row['tests'] == result['tests'] and row['reports'] == result['reports']
assert summary['focused']['tests'] == read(folder / summary['focused']['result'])['tests']['tests']
reports = 0
for label in ('before-21', 'focused-21a', 'adapter-21', 'focused-21', 'full-21', 'full-25'):
    result = read(folder / label / 'result.json')
    with zipfile.ZipFile(folder / label / 'reports.zip') as archive:
        names = archive.namelist()
        assert len(names) == result['reports'] and len(names) == len(set(names))
        assert {key: sum(int(ET.fromstring(archive.read(name)).get(key, '0')) for name in names)
                for key in ('tests', 'failures', 'errors', 'skipped')} == result['tests']
        if label in ('adapter-21', 'focused-21', 'full-21', 'full-25'):
            added = [name for name in names if name.endswith(('PlayerSettlementReviewAuthorizerTest.xml', 'SettlementReviewAuthorizationLifecycleTest.xml'))]
            assert len(added) == 2 and sum(int(ET.fromstring(archive.read(name)).get('tests')) for name in added) == 25
        reports += len(names)
    inputs = read(folder / label / 'source-hashes.json')
    with zipfile.ZipFile(folder / label / 'sources.zip') as archive:
        assert len(archive.namelist()) == len(inputs) and set(archive.namelist()) == set(inputs)
        for name, expected in inputs.items():
            assert sha(archive.read(name)) == expected, (label, name)
            if label in ('full-21', 'full-25'):
                assert sha((root / name).read_bytes()) == expected, name
if '--staged' in sys.argv:
    for name in [*manifest, 'manifest.json']:
        assert subprocess.check_output(['git', 'show', ':docs/evidence/p9/review-authorization/' + name], cwd=root) == (folder / name).read_bytes(), name
    for name in ('stargenesis-integrations/src/main/java/dev/stargenesis/integrations/SettlementReviewAuthorizer.java',
                 'stargenesis-integrations/src/main/java/dev/stargenesis/integrations/SettlementReviewCoordinator.java',
                 'stargenesis-integrations/src/main/java/dev/stargenesis/integrations/SettlementRecoveryGuard.java',
                 'stargenesis-integrations/src/test/java/dev/stargenesis/integrations/SettlementAuthorityCoordinatorTest.java',
                 'stargenesis-paper/src/main/java/dev/stargenesis/paper/settlement/PlayerSettlementReviewAuthorizer.java',
                 'stargenesis-paper/src/main/resources/plugin.yml',
                 'stargenesis-paper/src/test/java/dev/stargenesis/paper/settlement/PlayerSettlementReviewAuthorizerTest.java',
                 'stargenesis-paper/src/test/java/dev/stargenesis/paper/settlement/SettlementReviewAuthorizationLifecycleTest.java'):
        assert subprocess.check_output(['git', 'show', ':' + name], cwd=root) == (root / name).read_bytes(), name
print(json.dumps({'passed': True, 'files': len(manifest), 'reports': reports, 'staged': '--staged' in sys.argv}))
