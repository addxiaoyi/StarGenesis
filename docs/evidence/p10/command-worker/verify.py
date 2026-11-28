from collections import Counter
from pathlib import Path
import hashlib
import json
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile

root = Path(__file__).resolve().parents[2]
folder = root/'docs/evidence/p10/command-worker'
read = lambda path: json.loads(path.read_text(encoding='utf-8'))
sha = lambda data: hashlib.sha256(data).hexdigest()
summary, matrix, manifest = (read(folder/name) for name in ('summary.json','matrix.json','manifest.json'))
for name, expected in manifest.items():
    data = (folder/name).read_bytes()
    assert sha(data) == expected['sha256'] and len(data) == expected['bytes'], name
    if '--staged' in sys.argv:
        path = (folder/name).relative_to(root).as_posix()
        assert subprocess.check_output(['git','show',':'+path],cwd=root) == data, path
inputs = read(folder/'focused-21a/source-hashes.json')
with zipfile.ZipFile(folder/'source.zip') as archive:
    assert len(archive.namelist()) == len(set(archive.namelist())) == len(inputs) == 315
    assert {name:sha(archive.read(name)) for name in archive.namelist()} == inputs
assert all(sha((root/name).read_bytes()) == value for name,value in inputs.items())
reports = 0
observed = {}
for jdk in ('21','25'):
    cases, suites = Counter(), set()
    for batch in (row for row in matrix['batches'] if row['jdk'] == jdk):
        location = folder/Path(batch['result']).parent
        result = read(location/'result.json')
        assert result['passed'] and result['exitCode'] == 0
        assert read(location/'source-hashes.json') == inputs
        totals = dict(tests=0, failures=0, errors=0, skipped=0)
        with zipfile.ZipFile(location/'reports.zip') as archive:
            assert len(archive.namelist()) == result['reports']
            for name in archive.namelist():
                suite = ET.fromstring(archive.read(name))
                assert suite.get('name') not in suites
                suites.add(suite.get('name'))
                cases.update((case.get('classname'),case.get('name')) for case in suite.findall('testcase'))
                for key in totals: totals[key] += int(suite.get(key,'0'))
            reports += len(archive.namelist())
        assert totals == batch['tests'] == result['tests']
    assert len(cases) == sum(cases.values()) == 896 and len(suites) == 104
    assert suites == set(matrix['testSourceInventory'])
    observed[jdk] = cases
assert observed['21'] == observed['25']
with zipfile.ZipFile(folder/'focused-21a/reports.zip') as archive:
    assert len(archive.namelist()) == 5
    assert sum(int(ET.fromstring(archive.read(name)).get('tests')) for name in archive.namelist()) == 70
    reports += len(archive.namelist())
assert reports == summary['archivedReports'] == 213
for name, expected in summary['sourceSha256'].items():
    data = (root/name).read_bytes()
    assert sha(data) == expected
    if '--staged' in sys.argv:
        staged = subprocess.check_output(['git','show',':'+name],cwd=root)
        assert staged.replace(b'\r\n',b'\n') == data.replace(b'\r\n',b'\n'), name
print(json.dumps({'passed':True,'files':len(manifest),'reports':reports,'testsPerJdk':896,'sourceInputs':len(inputs)}))
