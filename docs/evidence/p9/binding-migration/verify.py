from collections import Counter
from pathlib import Path
import hashlib, json, subprocess, sys, zipfile
import xml.etree.ElementTree as ET

root = Path(__file__).resolve().parents[2]
if root.name != 'StarGenesis': root = Path.cwd()
out = root / 'docs/evidence/p9/binding-migration'
sys.path.insert(0, str(root / 'scripts'))
import build_release_candidate as builder
def read(path): return json.loads(path.read_text(encoding='utf-8-sig'))
def sha(data): return hashlib.sha256(data).hexdigest()
def cases(suite): return Counter((case.get('classname'), case.get('name')) for case in suite.findall('testcase'))
manifest = read(out / 'manifest.json')
assert set(manifest) == {p.relative_to(out).as_posix() for p in out.rglob('*') if p.is_file() and p.name != 'manifest.json'}
for name, record in manifest.items():
    data = (out / name).read_bytes()
    assert len(data) == record['bytes'] and sha(data) == record['sha256'], name
inputs = read(out / 'source-hashes.json')
assert len(inputs) == 333 and inputs == builder.build_input_hashes(root)
with zipfile.ZipFile(out / 'source.zip') as archive:
    assert {name: sha(archive.read(name)) for name in archive.namelist()} == inputs
    if '--staged' in sys.argv:
        for name in inputs:
            staged = subprocess.check_output(['git', 'show', ':' + name], cwd=root)
            assert staged.replace(b'\r\n', b'\n') == archive.read(name).replace(b'\r\n', b'\n'), name
summary = read(out / 'summary.json')
baseline_info = summary['baselineReports']
baseline_path = root / baseline_info['path']
assert sha(baseline_path.read_bytes()) == baseline_info['sha256']
baseline = Counter()
with zipfile.ZipFile(baseline_path) as archive:
    for name in archive.namelist(): baseline.update(cases(ET.fromstring(archive.read(name))))
assert sum(baseline.values()) == 274
observed = {}
for jdk in ('21', '25'):
    target = out / ('focused-' + jdk)
    result = read(target / 'result.json')
    assert result['passed'] and result['exitCode'] == 0 and result['sourceUnchanged']
    assert read(target / 'source-hashes.json') == inputs
    seen = Counter()
    with zipfile.ZipFile(target / 'reports.zip') as archive:
        assert len(archive.namelist()) == 24
        for name in archive.namelist():
            suite = ET.fromstring(archive.read(name))
            assert all(int(suite.get(key, '0')) == 0 for key in ('failures', 'errors', 'skipped'))
            properties = {prop.get('name'): prop.get('value') for prop in suite.find('properties')}
            assert properties['java.specification.version'] == jdk
            seen.update(cases(suite))
    assert sum(seen.values()) == 297 and not baseline - seen
    assert [list(case) for case in sorted(seen - baseline)] == summary['newTestCases']
    observed[jdk] = seen
assert observed['21'] == observed['25']
deps = read(out / 'dependencies.json')
assert deps['checkedAfterRuns']['21'] == deps['checkedAfterRuns']['25']
assert sha((root / deps['baselineMetadata']['path']).read_bytes()) == deps['baselineMetadata']['sha256']
for name, digest in deps['checkedAfterRuns']['21'].items(): assert sha(Path(name).read_bytes()) == digest, name
assert all(check['exitCode'] == 0 for check in read(out / 'checks.json'))
with zipfile.ZipFile(out / 'resource-records.zip') as archive:
    for name, before in [('compression.json','space-before.json'), ('compression-2.json','space-before-2.json')]:
        result = json.loads(archive.read(name)); inventory = json.loads(archive.read(before))
        assert result['verifiedUnchanged'] and not result['changed'] and not result['added']
        assert all(call['exitCode'] == 0 for call in result['calls'])
        assert len(inventory) == result['files'] and sum(row['bytes'] for row in inventory.values()) == result['logicalBytes']
print(json.dumps(dict(passed=True, files=len(manifest), testsPerJdk=297, newTests=23, inputs=len(inputs))))
