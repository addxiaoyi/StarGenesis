from collections import Counter
from pathlib import Path
import hashlib
import json
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile

root = Path(__file__).resolve().parents[2]
folder = root / 'docs/evidence/p10/command-quota'
def read(path): return json.loads(path.read_text(encoding='utf-8-sig'))
def sha(data): return hashlib.sha256(data).hexdigest()

summary, matrix, manifest = (read(folder / name) for name in ('summary.json', 'matrix.json', 'manifest.json'))
assert {path.relative_to(folder).as_posix() for path in folder.rglob('*') if path.is_file()} == set(manifest) | {'manifest.json'}
for name, expected in manifest.items():
    data = (folder / name).read_bytes()
    assert sha(data) == expected['sha256'] and len(data) == expected['bytes'], name
    if '--staged' in sys.argv:
        path = (folder / name).relative_to(root).as_posix()
        assert subprocess.check_output(['git', 'show', ':' + path], cwd=root) == data, path
if '--staged' in sys.argv:
    path = (folder / 'manifest.json').relative_to(root).as_posix()
    assert subprocess.check_output(['git', 'show', ':' + path], cwd=root) == (folder / 'manifest.json').read_bytes()
inputs = read(folder / 'focused-21a/source-hashes.json')
before_inputs = read(folder / 'before-21/source-hashes.json')
for name, expected in (('source.zip', inputs), ('before-source.zip', before_inputs)):
    with zipfile.ZipFile(folder / name) as archive:
        assert len(archive.namelist()) == len(set(archive.namelist())) == len(expected) == 315
        assert {entry: sha(archive.read(entry)) for entry in archive.namelist()} == expected
assert all(sha((root / name).read_bytes()) == value for name, value in inputs.items())
reports = 0
observed = {}
for jdk in ('21', '25'):
    cases, suites = Counter(), set()
    for batch in (row for row in matrix['batches'] if row['jdk'] == jdk):
        location = folder / Path(batch['result']).parent
        result = read(location / 'result.json')
        assert result['passed'] and result['exitCode'] == 0 and result['sourceUnchanged']
        assert read(location / 'source-hashes.json') == inputs
        totals = dict(tests=0, failures=0, errors=0, skipped=0)
        with zipfile.ZipFile(location / 'reports.zip') as archive:
            assert len(archive.namelist()) == result['reports']
            for name in archive.namelist():
                suite = ET.fromstring(archive.read(name))
                assert suite.get('name') not in suites
                suites.add(suite.get('name'))
                cases.update((case.get('classname'), case.get('name')) for case in suite.findall('testcase'))
                for key in totals: totals[key] += int(suite.get(key, '0'))
            reports += len(archive.namelist())
        assert totals == batch['tests'] == result['tests']
        assert not any(totals[key] for key in ('failures', 'errors', 'skipped'))
    assert len(cases) == sum(cases.values()) == 903 and len(suites) == 104
    assert suites == set(matrix['testSourceInventory'])
    observed[jdk] = cases
assert observed['21'] == observed['25']
for label, expected_totals, expected_reports in (
        ('before-21', dict(tests=4, failures=4, errors=0, skipped=0), 1),
        ('focused-21a', dict(tests=65, failures=0, errors=0, skipped=0), 3)):
    totals = dict(tests=0, failures=0, errors=0, skipped=0)
    with zipfile.ZipFile(folder / label / 'reports.zip') as archive:
        assert len(archive.namelist()) == expected_reports
        for name in archive.namelist():
            suite = ET.fromstring(archive.read(name))
            for key in totals: totals[key] += int(suite.get(key, '0'))
            for case in suite.findall('testcase'):
                assert (case.get('classname'), case.get('name')) in observed['21']
        reports += len(archive.namelist())
    assert totals == expected_totals == read(folder / label / 'result.json')['tests']
assert reports == summary['archivedReports'] == 212
previous = root / 'docs/evidence/p10/command-worker'
old_cases = Counter()
for batch in (row for row in read(previous / 'matrix.json')['batches'] if row['jdk'] == '21'):
    with zipfile.ZipFile(previous / Path(batch['result']).parent / 'reports.zip') as archive:
        for name in archive.namelist():
            old_cases.update((case.get('classname'), case.get('name')) for case in ET.fromstring(archive.read(name)).findall('testcase'))
assert sum(old_cases.values()) == 896 and old_cases <= observed['21']
assert sum((observed['21'] - old_cases).values()) == summary['newTests'] == 7
for name, expected in summary['sourceSha256'].items():
    data = (root / name).read_bytes()
    assert sha(data) == expected
    if '--staged' in sys.argv:
        staged = subprocess.check_output(['git', 'show', ':' + name], cwd=root)
        assert staged.replace(b'\r\n', b'\n') == data.replace(b'\r\n', b'\n'), name
print(json.dumps({'passed': True, 'files': len(manifest), 'reports': reports, 'testsPerJdk': 903, 'sourceInputs': len(inputs)}))
