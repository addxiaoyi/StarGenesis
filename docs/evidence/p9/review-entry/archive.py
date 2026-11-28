from collections import Counter
from datetime import datetime, timezone
from pathlib import Path
import hashlib
import json
import re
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
def sha(path): return hashlib.sha256(path.read_bytes()).hexdigest()
def cases(suite): return Counter((c.get('classname'), c.get('name')) for c in suite.findall('testcase'))

base = read(work / 'base.json')['baseCommit']
assert subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=root, text=True).strip() == base
inputs = read(work / 'final-21/source-hashes.json')
first = read(work / 'first-21/source-hashes.json')
parent_dir = root / 'docs/evidence/p11/document-lock-nesting'
parent = read(parent_dir / 'focused-21/source-hashes.json')
assert len(inputs) == 326 and inputs == read(work / 'final-25/source-hashes.json') == builder.build_input_hashes(root)
assert len(parent) == 319 and parent.keys() < inputs.keys()
assert len(first) == 325 and first.keys() < inputs.keys()
changes = read(work / 'checks.json')['sourceSha256']
assert len(changes) == 10 and all(inputs[name] == digest for name, digest in changes.items())
assert set(changes) == (inputs.keys() - parent.keys()) | {n for n in parent if parent[n] != inputs[n]}
with zipfile.ZipFile(parent_dir / 'source.zip') as archive:
    assert len(archive.namelist()) == len(set(archive.namelist())) == len(parent)
    for name, digest in parent.items():
        data = archive.read(name)
        assert hashlib.sha256(data).hexdigest() == digest
        assert subprocess.check_output(['git', 'show', base + ':' + name], cwd=root).replace(b'\r\n', b'\n') == data.replace(b'\r\n', b'\n')
assert all(row['exitCode'] == 0 for row in read(work / 'checks.json')['checks'])
new_tests = {}
for name in changes:
    if not name.endswith('Test.java'): continue
    methods = re.findall(r'@Test\s+void\s+(\w+)\s*\(', (root / name).read_text(encoding='utf-8'))
    assert len(methods) == len(set(methods))
    new_tests['dev.stargenesis.paper.settlement.' + Path(name).stem] = methods
assert sum(map(len, new_tests.values())) == 31 and len(new_tests) == 3
baseline = {}
baseline_archives = [root / f'docs/evidence/p10/trust-history/java21-{g}/reports.zip'
                     for g in ('core', 'gameplay', 'communication', 'operations')]
baseline_archives.append(root / 'docs/evidence/p9/diagnostic-admission/focused-21/reports.zip')
for file in baseline_archives:
    with zipfile.ZipFile(file) as archive:
        for name in archive.namelist():
            suite = ET.fromstring(archive.read(name)); baseline[suite.get('name')] = cases(suite)
out = root / 'docs/evidence/p9/review-entry'
out.mkdir(parents=True, exist_ok=False)
(out / '.gitattributes').write_text('* -text -whitespace\n', encoding='utf-8', newline='\n')
observed = {}
suites_by_label = {}
report_count = 0
for label in ('first-21', 'final-21', 'final-25'):
    src = work / label; result = read(src / 'result.json')
    expected = first if label == 'first-21' else inputs
    assert read(src / 'source-hashes.json') == expected
    builder.verify_build_inputs(src / 'source', (), expected)
    reports = sorted((src / 'reports').rglob('TEST-*.xml'))
    totals = {key: 0 for key in ('tests', 'failures', 'errors', 'skipped')}
    seen = Counter(); suites = set()
    for path in reports:
        suite = ET.parse(path).getroot()
        assert suite.get('name') not in suites
        suites.add(suite.get('name')); seen.update(cases(suite))
        for key in totals: totals[key] += int(suite.get(key, '0'))
    assert result['tests'] == totals and result['reports'] == len(reports) and result['sourceUnchanged']
    assert result['passed'] and result['exitCode'] == 0
    assert totals == dict(tests=62 if label == 'first-21' else 258, failures=0, errors=0, skipped=0)
    assert len(reports) == (5 if label == 'first-21' else 22)
    observed[label] = seen; suites_by_label[label] = suites; report_count += len(reports)
    target = out / label; target.mkdir()
    for name in ('result.json', 'source-hashes.json', 'maven.log'): shutil.copy2(src / name, target / name)
    with zipfile.ZipFile(target / 'reports.zip', 'x', zipfile.ZIP_DEFLATED) as archive:
        for path in reports: archive.write(path, path.relative_to(src / 'reports').as_posix())
assert report_count == 49
assert observed['final-21'] == observed['final-25'] and observed['first-21'] <= observed['final-21']
old = Counter()
for cls in suites_by_label['final-21']:
    if cls in baseline: old.update(baseline[cls])
assert sum(old.values()) == 227 and old <= observed['final-21']
additions = observed['final-21'] - old
assert sum(additions.values()) == 31
assert additions == Counter((cls, method) for cls, methods in new_tests.items() for method in methods)
for label, name, hashes in (('first-21', 'first-source.zip', first), ('final-21', 'source.zip', inputs)):
    with zipfile.ZipFile(out / name, 'x', zipfile.ZIP_DEFLATED) as archive:
        for n, digest in hashes.items():
            path = work / label / 'source' / n
            assert sha(path) == digest
            archive.write(path, n)
shutil.copy2(parent_dir / 'source.zip', out / 'parent-source.zip')
shutil.copy2(parent_dir / 'focused-21/source-hashes.json', out / 'parent-source-hashes.json')
for name in ('base.json', 'checks.json', 'check-0.log', 'admission.jsonl', 'validate.py', 'run_when_available.py', 'archive.py', 'verify.py'):
    shutil.copy2(work / name, out / name)
summary = dict(recordedAt=datetime.now(timezone.utc).isoformat(), baseCommit=base, newTests=31,
               selectedSuites=sorted(suites_by_label['final-21']), testsPerJdk=258, reportsPerJdk=22,
               archivedReports=49, sourceInputs=326, sourceSha256=changes, exactTestCasesMatchAcrossJdks=True,
               existingCasesPreserved=227, newTestMethods=new_tests,
               baselineReportArchives={p.relative_to(root).as_posix(): sha(p) for p in baseline_archives},
               change='Opt-in player settlement review commands and owned worker lifecycle, strict named provider registration pinning, region permissions, bounded session receipts and offline idempotent historical retry. Real asset execution remains disabled;review only queries external history and atomically records evidence.',
               limits=[
                   'Both Windows Microsoft JDK21/25 independently compiled5 base modules and passed258 related tests in22 suites. The same227 prior cases remain,plus31 new. No fresh full default suite or optional profiles.',
                   'Intermediate first-21 passed62 tests/5 suites on325 inputs. Final adds facade tests and three command cases plus extends fixture. Intermediate source/report identity is preserved separately;no failed negative regression is claimed for new APIs absent at parent.',
                   'Parent319 source files match git base after newline normalization;final has7 additions and3 changed existing inputs. Final326 byte identities match across both JDK snapshots and the workspace. Compiled main plugin wiring and real controller lifecycle are covered;JavaPlugin actual server instantiation is not.',
                   'Temporary files and strict Bukkit/entity scheduler/service-registration proxies verify player/worker separation,permissions,provider replacement,stored review,old unbound rejection,retry,quotas,close/lease and failure messages. These are not real provider history,Paper/Folia,RCON or phase acceptance.',
                   'Provider name/descriptor are declarations,not authentication. Checks are not atomic leases and cannot detect withdrawal restored between observations. Observed registration withdrawal permanently invalidates a request. Last authorization can race a commit;completed writes remain real.',
                   'Explicit logical tick is an audit input,not server or wall time. It is checked against persisted review history. No trade begin/advance/apply/refund or automatic legacy binding route is exposed.',
                   'Serial192MiB heap/128MiB metaspace with1000MiB physical+commit,256MiB disk and zero otherJava admission. No OOM,test failure,candidate,server,push or acceptance. Module boundary check passed;Python/Node production sources unchanged and their tests not rerun.',
                   'Default973 tests/110 suites and all-profile1017/114 are inventory expectations only. Last full default run remains917 at e47ed8d.',
               ])
(out / 'summary.json').write_text(json.dumps(summary, indent=2, ensure_ascii=False) + '\n', encoding='utf-8')
manifest = {path.relative_to(out).as_posix(): dict(sha256=sha(path), bytes=path.stat().st_size)
            for path in sorted(out.rglob('*')) if path.is_file()}
(out / 'manifest.json').write_text(json.dumps(manifest, indent=2) + '\n')
print(json.dumps(dict(files=len(manifest), reports=report_count, testsPerJdk=258, newTests=31, sourceInputs=326)))
