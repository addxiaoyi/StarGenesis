from collections import Counter
from pathlib import Path
import hashlib
import json
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile

root = Path(__file__).resolve().parents[2]
out = root / 'docs/evidence/p9/review-entry'
def read(path): return json.loads(path.read_text(encoding='utf-8-sig'))
def sha(data): return hashlib.sha256(data).hexdigest()
def cases(suite): return Counter((c.get('classname'), c.get('name')) for c in suite.findall('testcase'))
summary = read(out / 'summary.json'); manifest = read(out / 'manifest.json')
assert {p.relative_to(out).as_posix() for p in out.rglob('*') if p.is_file()} == set(manifest) | {'manifest.json'}
for name, expected in manifest.items():
    data = (out / name).read_bytes()
    assert sha(data) == expected['sha256'] and len(data) == expected['bytes']
    if '--staged' in sys.argv:
        assert subprocess.check_output(['git', 'show', ':' + (out / name).relative_to(root).as_posix()], cwd=root) == data
if '--staged' in sys.argv:
    assert subprocess.check_output(['git', 'show', ':' + (out / 'manifest.json').relative_to(root).as_posix()], cwd=root) == (out / 'manifest.json').read_bytes()
inputs = read(out / 'final-21/source-hashes.json'); first = read(out / 'first-21/source-hashes.json')
parent = read(out / 'parent-source-hashes.json')
for name, hashes, count in (('source.zip', inputs, 326), ('first-source.zip', first, 325), ('parent-source.zip', parent, 319)):
    with zipfile.ZipFile(out / name) as archive:
        assert len(archive.namelist()) == len(set(archive.namelist())) == count
        assert {n: sha(archive.read(n)) for n in archive.namelist()} == hashes
assert all(sha((root / n).read_bytes()) == digest for n, digest in inputs.items())
assert set(summary['sourceSha256']) == (inputs.keys() - parent.keys()) | {n for n in parent if parent[n] != inputs[n]}
assert len(summary['sourceSha256']) == 10
observed = {}; reports = 0
for label in ('first-21', 'final-21', 'final-25'):
    result = read(out / label / 'result.json'); totals = {k: 0 for k in ('tests', 'failures', 'errors', 'skipped')}
    seen = Counter(); suites = set()
    assert read(out / label / 'source-hashes.json') == (first if label == 'first-21' else inputs)
    with zipfile.ZipFile(out / label / 'reports.zip') as archive:
        assert len(archive.namelist()) == len(set(archive.namelist())) == result['reports']
        reports += len(archive.namelist())
        for name in archive.namelist():
            suite = ET.fromstring(archive.read(name)); assert suite.get('name') not in suites
            suites.add(suite.get('name')); seen.update(cases(suite))
            for key in totals: totals[key] += int(suite.get(key, '0'))
    assert result['tests'] == totals and result['sourceUnchanged'] and result['passed'] and result['exitCode'] == 0
    assert totals == dict(tests=62 if label == 'first-21' else 258, failures=0, errors=0, skipped=0)
    assert result['reports'] == (5 if label == 'first-21' else 22)
    if label != 'first-21': assert suites == set(summary['selectedSuites'])
    observed[label] = seen
assert observed['final-21'] == observed['final-25'] and observed['first-21'] <= observed['final-21']
baseline = {}
for name, digest in summary['baselineReportArchives'].items():
    path = root / name; assert sha(path.read_bytes()) == digest
    with zipfile.ZipFile(path) as archive:
        for member in archive.namelist():
            suite = ET.fromstring(archive.read(member)); baseline[suite.get('name')] = cases(suite)
old = Counter()
for cls in summary['selectedSuites']:
    if cls in baseline: old.update(baseline[cls])
assert sum(old.values()) == 227 and old <= observed['final-21']
added = observed['final-21'] - old
assert sum(added.values()) == 31 and added == Counter((cls, method) for cls, methods in summary['newTestMethods'].items() for method in methods)
assert reports == summary['archivedReports'] == 49
for name, digest in summary['sourceSha256'].items():
    data = (root / name).read_bytes(); assert sha(data) == digest
    if '--staged' in sys.argv:
        assert subprocess.check_output(['git', 'show', ':' + name], cwd=root).replace(b'\r\n', b'\n') == data.replace(b'\r\n', b'\n')
print(json.dumps(dict(passed=True, files=len(manifest), reports=reports, testsPerJdk=258, newTests=31, sourceInputs=326)))
