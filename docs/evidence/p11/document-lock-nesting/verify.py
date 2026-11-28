from collections import Counter
from pathlib import Path
import hashlib
import json
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile

root = Path(__file__).resolve().parents[2]
out = root / 'docs/evidence/p11/document-lock-nesting'
def read(path): return json.loads(path.read_text(encoding='utf-8-sig'))
def sha(data): return hashlib.sha256(data).hexdigest()
def cases(suite): return Counter((c.get('classname'), c.get('name')) for c in suite.findall('testcase'))
summary = read(out / 'summary.json')
manifest = read(out / 'manifest.json')
assert {p.relative_to(out).as_posix() for p in out.rglob('*') if p.is_file()} == set(manifest) | {'manifest.json'}
for name, expected in manifest.items():
    data = (out / name).read_bytes()
    assert sha(data) == expected['sha256'] and len(data) == expected['bytes']
    if '--staged' in sys.argv:
        assert subprocess.check_output(['git', 'show', ':' + (out / name).relative_to(root).as_posix()], cwd=root) == data
if '--staged' in sys.argv:
    assert subprocess.check_output(['git', 'show', ':' + (out / 'manifest.json').relative_to(root).as_posix()], cwd=root) == (out / 'manifest.json').read_bytes()
inputs = read(out / 'focused-21/source-hashes.json')
before = read(out / 'before-21/source-hashes.json')
assert {name for name in inputs if inputs[name] != before[name]} == {'stargenesis-paper/src/main/java/dev/stargenesis/paper/runtime/DocumentDirectoryLock.java'}
for name, hashes in (('source.zip', inputs), ('before-source.zip', before)):
    with zipfile.ZipFile(out / name) as archive:
        assert len(archive.namelist()) == len(set(archive.namelist())) == 319
        assert {n: sha(archive.read(n)) for n in archive.namelist()} == hashes
assert all(sha((root / name).read_bytes()) == digest for name, digest in inputs.items())
observed = {}
reports = 0
for label in ('before-21', 'focused-21', 'focused-25'):
    result = read(out / label / 'result.json')
    totals = {k: 0 for k in ('tests', 'failures', 'errors', 'skipped')}
    seen = Counter()
    suites = set()
    assert read(out / label / 'source-hashes.json') == (before if label == 'before-21' else inputs)
    with zipfile.ZipFile(out / label / 'reports.zip') as archive:
        assert len(archive.namelist()) == len(set(archive.namelist())) == result['reports']
        reports += len(archive.namelist())
        for name in archive.namelist():
            suite = ET.fromstring(archive.read(name))
            assert suite.get('name') not in suites
            suites.add(suite.get('name'))
            seen.update(cases(suite))
            for key in totals: totals[key] += int(suite.get(key, '0'))
    assert result['tests'] == totals and result['sourceUnchanged']
    assert totals == (dict(tests=2, failures=2, errors=0, skipped=0) if label == 'before-21' else dict(tests=72, failures=0, errors=0, skipped=0))
    assert result['passed'] == (label != 'before-21') and result['exitCode'] == (1 if label == 'before-21' else 0)
    if label != 'before-21': assert suites == set(summary['selectedSuites'])
    observed[label] = seen
assert observed['focused-21'] == observed['focused-25'] and observed['before-21'] <= observed['focused-21']
old = Counter()
for group in ('core', 'gameplay', 'communication', 'operations'):
    with zipfile.ZipFile(root / f'docs/evidence/p10/trust-history/java21-{group}/reports.zip') as archive:
        for name in archive.namelist():
            suite = ET.fromstring(archive.read(name))
            if suite.get('name') in summary['selectedSuites']: old.update(cases(suite))
assert sum(old.values()) == 68 and old <= observed['focused-21'] and sum((observed['focused-21'] - old).values()) == 4
assert reports == summary['archivedReports'] == 21
for name, digest in summary['sourceSha256'].items():
    data = (root / name).read_bytes()
    assert sha(data) == digest
    if '--staged' in sys.argv:
        assert subprocess.check_output(['git', 'show', ':' + name], cwd=root).replace(b'\r\n', b'\n') == data.replace(b'\r\n', b'\n')
print(json.dumps(dict(passed=True, files=len(manifest), reports=reports, testsPerJdk=72, newTests=4, sourceInputs=319)))
