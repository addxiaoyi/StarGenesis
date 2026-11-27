from pathlib import Path
import hashlib
import json
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile

root = Path(__file__).resolve().parents[2]
folder = root / 'docs/evidence/p7/store-lock'

def read(path): return json.loads(path.read_text(encoding='utf-8'))
def sha(data): return hashlib.sha256(data).hexdigest()

manifest = read(folder / 'manifest.json')['files']
assert {p.relative_to(folder).as_posix() for p in folder.rglob('*') if p.is_file()} == set(manifest) | {'manifest.json'}
for name, row in manifest.items():
    data = (folder / name).read_bytes()
    assert len(data) == row['bytes'] and sha(data) == row['sha256'], name
reports = 0
summary = read(folder / 'summary.json')
assert summary['unitChecksPassed'] is True and summary['phaseGatesPassed'] is False
assert summary['newTests'] == 14
assert summary['beforeFix']['tests'] == read(folder / summary['beforeFix']['result'])['tests']
for version, row in summary['java'].items():
    result = read(folder / row['result'])
    assert result['passed'] and row['tests'] == result['tests'] and row['reports'] == result['reports']
assert summary['focused']['tests'] == read(folder / summary['focused']['result'])['tests']['tests']
for label in ('before', 'focused-21', 'focused-21b', 'before-corrected', 'full-21', 'full-25', 'focused-25', 'full-21b', 'full-25b'):
    result = read(folder / label / 'result.json')
    with zipfile.ZipFile(folder / label / 'reports.zip') as archive:
        names = archive.namelist()
        assert len(names) == result['reports'] and len(names) == len(set(names))
        totals = {key: sum(int(ET.fromstring(archive.read(name)).get(key, '0')) for name in names)
                  for key in ('tests', 'failures', 'errors', 'skipped')}
        assert totals == result['tests']
        reports += len(names)
        arena = [name for name in names if name.endswith('TEST-dev.stargenesis.paper.arena.ArenaRulesetStoreConcurrencyTest.xml')]
        assert len(arena) == 1 and int(ET.fromstring(archive.read(arena[0])).get('tests')) == summary['newTests']
    inputs = read(folder / label / 'source-hashes.json')
    with zipfile.ZipFile(folder / label / 'sources.zip') as archive:
        assert len(archive.namelist()) == len(inputs) and set(archive.namelist()) == set(inputs)
        for name, expected in inputs.items():
            assert sha(archive.read(name)) == expected, (label, name)
            if label in ('full-21b', 'full-25b'):
                assert sha((root / name).read_bytes()) == expected, name
if '--staged' in sys.argv:
    prefix = 'docs/evidence/p7/store-lock/'
    for name in [*manifest, 'manifest.json']:
        assert subprocess.check_output(['git', 'show', ':' + prefix + name], cwd=root) == (folder / name).read_bytes(), name
    for name in ('stargenesis-paper/src/main/java/dev/stargenesis/paper/arena/ArenaRulesetStore.java',
                 'stargenesis-paper/src/test/java/dev/stargenesis/paper/arena/ArenaRulesetStoreConcurrencyTest.java',
                 'stargenesis-paper/src/test/java/dev/stargenesis/paper/runtime/DocumentWriteRace.java'):
        staged = subprocess.check_output(['git', 'show', ':' + name], cwd=root)
        assert staged == (root / name).read_bytes(), name
print(json.dumps({'passed': True, 'files': len(manifest), 'reports': reports, 'staged': '--staged' in sys.argv}))
