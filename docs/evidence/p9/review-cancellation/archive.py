from collections import Counter
from datetime import datetime, timezone
from pathlib import Path
import hashlib
import json
import shutil
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile

root = Path(__file__).resolve().parents[2]
work = Path(__file__).resolve().parent
sys.path.insert(0, str(root / 'scripts'))
import build_release_candidate as builder

def read(path): return json.loads(path.read_text(encoding='utf-8-sig'))
def digest(data): return hashlib.sha256(data).hexdigest()
def cases(suite): return Counter((c.get('classname'), c.get('name')) for c in suite.findall('testcase'))

base = read(work / 'base.json')['baseCommit']
assert subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=root, text=True).strip() == base
parent_dir = root / 'docs/evidence/p9/review-entry'
parent = read(parent_dir / 'final-21/source-hashes.json')
negative = read(work / 'negative-21/source-hashes.json')
inputs = read(work / 'focused-21/source-hashes.json')
assert len(parent) == 326 and len(inputs) == len(negative) == 327
assert inputs == read(work / 'focused-25/source-hashes.json') == builder.build_input_hashes(root)
assert all(negative[n] == value for n, value in parent.items())
assert negative.keys() - parent.keys() == {'stargenesis-paper/src/test/java/dev/stargenesis/paper/settlement/SettlementReviewCancellationTest.java'}
changes = read(work / 'checks.json')['sourceSha256']
assert changes == {n: value for n, value in inputs.items() if parent.get(n) != value} and len(changes) == 6
assert all(row['exitCode'] == 0 for row in read(work / 'checks.json')['checks'])
with zipfile.ZipFile(parent_dir / 'source.zip') as archive:
    assert len(archive.namelist()) == len(set(archive.namelist())) == len(parent)
    for name, value in parent.items():
        data = archive.read(name)
        assert digest(data) == value
        assert subprocess.check_output(['git', 'show', base + ':' + name], cwd=root).replace(b'\r\n', b'\n') == data.replace(b'\r\n', b'\n')
baseline = Counter()
with zipfile.ZipFile(parent_dir / 'final-21/reports.zip') as archive:
    for name in archive.namelist(): baseline.update(cases(ET.fromstring(archive.read(name))))
assert sum(baseline.values()) == 258
out = root / 'docs/evidence/p9/review-cancellation'
out.mkdir(parents=True, exist_ok=False)
(out / '.gitattributes').write_text('* -text -whitespace\n', encoding='utf-8', newline='\n')
observed = {}; failures = {}; suites_by_label = {}; report_count = 0
for label in ('negative-21', 'focused-21', 'focused-25'):
    src = work / label; result = read(src / 'result.json')
    expected = negative if label == 'negative-21' else inputs
    assert read(src / 'source-hashes.json') == expected
    builder.verify_build_inputs(src / 'source', (), expected)
    reports = sorted((src / 'reports').rglob('TEST-*.xml'))
    totals = {key: 0 for key in ('tests', 'failures', 'errors', 'skipped')}
    seen = Counter(); failed = Counter(); suites = set()
    for path in reports:
        suite = ET.parse(path).getroot(); assert suite.get('name') not in suites
        suites.add(suite.get('name')); seen.update(cases(suite))
        failed.update((c.get('classname'), c.get('name')) for c in suite.findall('testcase') if c.find('failure') is not None)
        for key in totals: totals[key] += int(suite.get(key, '0'))
    assert result['tests'] == totals and result['reports'] == len(reports) and result['sourceUnchanged']
    if label == 'negative-21':
        assert not result['passed'] and result['exitCode'] != 0
        assert totals == dict(tests=2, failures=2, errors=0, skipped=0) and len(reports) == 1 and failed == seen
    else:
        assert result['passed'] and result['exitCode'] == 0
        assert totals == dict(tests=274, failures=0, errors=0, skipped=0) and len(reports) == 23
    observed[label] = seen; failures[label] = failed; suites_by_label[label] = suites; report_count += len(reports)
    target = out / label; target.mkdir()
    for name in ('result.json', 'source-hashes.json', 'maven.log'): shutil.copy2(src / name, target / name)
    with zipfile.ZipFile(target / 'reports.zip', 'x', zipfile.ZIP_DEFLATED) as archive:
        for path in reports: archive.write(path, path.relative_to(src / 'reports').as_posix())
assert report_count == 47 and observed['focused-21'] == observed['focused-25']
assert baseline <= observed['focused-21'] and observed['negative-21'] <= observed['focused-21']
additions = observed['focused-21'] - baseline
assert sum(additions.values()) == 16 and all(n == 1 for n in additions.values())
for label, name, hashes in (('negative-21', 'negative-source.zip', negative), ('focused-21', 'source.zip', inputs)):
    with zipfile.ZipFile(out / name, 'x', zipfile.ZIP_DEFLATED) as archive:
        for n, value in hashes.items():
            path = work / label / 'source' / n; assert digest(path.read_bytes()) == value
            archive.write(path, n)
shutil.copy2(parent_dir / 'source.zip', out / 'parent-source.zip')
shutil.copy2(parent_dir / 'final-21/source-hashes.json', out / 'parent-source-hashes.json')
for name in ('base.json', 'checks.json', 'check-0.log', 'check-1.log', 'admission.jsonl', 'validate.py', 'run_when_available.py', 'checks.py', 'archive.py', 'verify.py'):
    shutil.copy2(work / name, out / name)
baseline_path = parent_dir / 'final-21/reports.zip'
summary = dict(recordedAt=datetime.now(timezone.utc).isoformat(), baseCommit=base, newTests=16,
    selectedSuites=sorted(suites_by_label['focused-21']), testsPerJdk=274, reportsPerJdk=23, archivedReports=47,
    sourceInputs=327, sourceSha256=changes, exactTestCasesMatchAcrossJdks=True, existingCasesPreserved=258,
    newTestCases=[list(case) for case in sorted(additions)], negativeTestCases=[list(case) for case in sorted(failures['negative-21'])],
    baselineReportArchives={baseline_path.relative_to(root).as_posix(): digest(baseline_path.read_bytes())},
    change='P9 session-bound reconcile-cancel command, monotonic 30-second queue/saga-lock start deadline, and drained-task admission accounting. Running commits keep actual results.',
    limits=[
        'Both Windows JDK21/25 independently compiled five base modules and passed the same274 selected tests/23 suites;258 parent cases preserved plus16 new. No full default or optional profile run.',
        'Old production exactly matches parent326 inputs. With two new tests only,it failed both queued cancellation and queued start-deadline cases. Negative327 input snapshot preserves the two-case test version;final327 inputs include its expanded11-case suite plus5 service cases.',
        'Real temporary repository/worker and strict Bukkit/scheduler/registration proxies. No actual Paper/Folia server,real provider,assets,phase acceptance,candidate,release or push.',
        'Start deadline checks occur when worker advances and after saga lock acquisition;no timer forcibly removes queued work or interrupts a running storage/provider callback. Permission waits keep their existing separate timeout.',
        'Cancellation does not roll back a commit already entered;the original committed-success race test remains. Completed cancelled receipts retain admission until actual task drain or full worker stop,as well as60-second result retention.',
        'Serial192MiB heap/128MiB metaspace;1000MiB physical+commit,256MiB disk and zero otherJava admission. Admission deferrals are recorded;other processes are not terminated.',
        'Module boundary and whitespace checks passed. Python/Node production unchanged and their unit suites not rerun. Default989/111 and all-profile1033/115 are inventory expectations,not fresh results;last full default remains917 at e47ed8d.'
    ])
(out / 'summary.json').write_text(json.dumps(summary, indent=2, ensure_ascii=False) + '\n', encoding='utf-8')
manifest = {p.relative_to(out).as_posix(): dict(sha256=digest(p.read_bytes()), bytes=p.stat().st_size)
            for p in sorted(out.rglob('*')) if p.is_file()}
(out / 'manifest.json').write_text(json.dumps(manifest, indent=2) + '\n')
print(json.dumps(dict(files=len(manifest), reports=report_count, testsPerJdk=274, newTests=16, sourceInputs=327)))
