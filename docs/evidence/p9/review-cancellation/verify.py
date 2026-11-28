from collections import Counter
from pathlib import Path
import hashlib
import json
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile

root = Path(__file__).resolve().parents[2]
out = root / 'docs/evidence/p9/review-cancellation'
def read(path): return json.loads(path.read_text(encoding='utf-8-sig'))
def sha(data): return hashlib.sha256(data).hexdigest()
def cases(suite): return Counter((c.get('classname'), c.get('name')) for c in suite.findall('testcase'))

summary = read(out / 'summary.json'); manifest = read(out / 'manifest.json')
assert {p.relative_to(out).as_posix() for p in out.rglob('*') if p.is_file()} == set(manifest) | {'manifest.json'}
for name, value in manifest.items():
    data = (out / name).read_bytes()
    assert sha(data) == value['sha256'] and len(data) == value['bytes']
    if '--staged' in sys.argv:
        assert subprocess.check_output(['git', 'show', ':' + (out / name).relative_to(root).as_posix()], cwd=root) == data
if '--staged' in sys.argv:
    assert subprocess.check_output(['git', 'show', ':' + (out / 'manifest.json').relative_to(root).as_posix()], cwd=root) == (out / 'manifest.json').read_bytes()
inputs = read(out / 'focused-21/source-hashes.json'); negative = read(out / 'negative-21/source-hashes.json')
parent = read(out / 'parent-source-hashes.json')
for name, hashes, count in (('source.zip', inputs, 327), ('negative-source.zip', negative, 327), ('parent-source.zip', parent, 326)):
    with zipfile.ZipFile(out / name) as archive:
        assert len(archive.namelist()) == len(set(archive.namelist())) == count
        assert {n: sha(archive.read(n)) for n in archive.namelist()} == hashes
assert all(sha((root / n).read_bytes()) == value for n, value in inputs.items())
assert all(negative[n] == value for n, value in parent.items())
assert negative.keys() - parent.keys() == {'stargenesis-paper/src/test/java/dev/stargenesis/paper/settlement/SettlementReviewCancellationTest.java'}
assert summary['sourceSha256'] == {n: value for n, value in inputs.items() if parent.get(n) != value}
assert len(summary['sourceSha256']) == 6
observed = {}; reports = 0
for label in ('negative-21', 'focused-21', 'focused-25'):
    result = read(out / label / 'result.json'); totals = {k: 0 for k in ('tests', 'failures', 'errors', 'skipped')}
    seen = Counter(); failed = Counter(); suites = set()
    assert read(out / label / 'source-hashes.json') == (negative if label == 'negative-21' else inputs)
    with zipfile.ZipFile(out / label / 'reports.zip') as archive:
        assert len(archive.namelist()) == len(set(archive.namelist())) == result['reports']
        reports += len(archive.namelist())
        for name in archive.namelist():
            suite = ET.fromstring(archive.read(name)); assert suite.get('name') not in suites
            suites.add(suite.get('name')); seen.update(cases(suite))
            failed.update((c.get('classname'), c.get('name')) for c in suite.findall('testcase') if c.find('failure') is not None)
            for key in totals: totals[key] += int(suite.get(key, '0'))
    assert result['tests'] == totals and result['sourceUnchanged']
    if label == 'negative-21':
        assert not result['passed'] and result['exitCode'] != 0
        assert totals == dict(tests=2, failures=2, errors=0, skipped=0) and result['reports'] == 1
        assert seen == failed == Counter(tuple(c) for c in summary['negativeTestCases'])
    else:
        assert result['passed'] and result['exitCode'] == 0
        assert totals == dict(tests=274, failures=0, errors=0, skipped=0) and result['reports'] == 23
        assert suites == set(summary['selectedSuites'])
    observed[label] = seen
assert observed['focused-21'] == observed['focused-25'] and observed['negative-21'] <= observed['focused-21']
baseline = Counter()
for name, value in summary['baselineReportArchives'].items():
    path = root / name; assert sha(path.read_bytes()) == value
    with zipfile.ZipFile(path) as archive:
        for member in archive.namelist(): baseline.update(cases(ET.fromstring(archive.read(member))))
assert sum(baseline.values()) == 258 and baseline <= observed['focused-21']
added = observed['focused-21'] - baseline
assert sum(added.values()) == 16 and added == Counter(tuple(c) for c in summary['newTestCases'])
assert reports == summary['archivedReports'] == 47
for name, value in summary['sourceSha256'].items():
    data = (root / name).read_bytes(); assert sha(data) == value
    if '--staged' in sys.argv:
        assert subprocess.check_output(['git', 'show', ':' + name], cwd=root).replace(b'\r\n', b'\n') == data.replace(b'\r\n', b'\n')
print(json.dumps(dict(passed=True, files=len(manifest), reports=reports, testsPerJdk=274, newTests=16, sourceInputs=327)))
