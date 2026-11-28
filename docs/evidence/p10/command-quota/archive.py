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
def sha(path): return hashlib.sha256(path.read_bytes()).hexdigest()

matrix = read(work / 'matrix.json')
assert matrix['passed']
inputs = read(work / 'focused-21a/source-hashes.json')
before_inputs = read(work / 'before-21/source-hashes.json')
implementation = read(work / 'implementation.json')
assert inputs == builder.build_input_hashes(root)
tracked = set(subprocess.check_output(['git', 'ls-files'], cwd=root, text=True).splitlines())
assert len(inputs) == 315 and set(inputs) <= tracked
assert set(inputs) == set(before_inputs)
assert {name for name in inputs if inputs[name] != before_inputs[name]} == set(implementation['files'])
for name, expected in implementation['files'].items(): assert sha(root / name) == expected
runtime = 'stargenesis-paper/src/main/java/dev/stargenesis/paper/design/DesignCommandRuntime.java'
baseline = subprocess.check_output(['git', 'show', implementation['baseCommit'] + ':' + runtime], cwd=root)
assert baseline.replace(b'\r\n', b'\n') == (work / 'before-21/source' / runtime).read_bytes().replace(b'\r\n', b'\n')
checks = read(work / 'checks.json')
assert all(row['exitCode'] == 0 for row in checks['checks'])
out = root / 'docs/evidence/p10/command-quota'
out.mkdir(parents=True, exist_ok=False)
(out / '.gitattributes').write_text('* -text -whitespace\n', encoding='utf-8', newline='\n')
labels = ['before-21', 'focused-21a'] + [Path(row['result']).parent.as_posix() for row in matrix['batches']]
report_count = 0
for label in labels:
    folder, target = work / label, out / label
    result = read(folder / 'result.json')
    expected_inputs = before_inputs if label == 'before-21' else inputs
    assert read(folder / 'source-hashes.json') == expected_inputs
    builder.verify_build_inputs(folder / 'source', (), expected_inputs)
    reports = sorted((folder / 'reports').rglob('TEST-*.xml'))
    assert len(reports) == result['reports']
    totals = {key: sum(int(ET.parse(path).getroot().get(key, '0')) for path in reports)
              for key in ('tests', 'failures', 'errors', 'skipped')}
    assert totals == result['tests'] and result['sourceUnchanged']
    if label == 'before-21':
        assert not result['passed'] and result['exitCode'] == 1
        assert totals == dict(tests=4, failures=4, errors=0, skipped=0)
    else:
        assert result['passed'] and result['exitCode'] == 0
        assert not any(totals[key] for key in ('failures', 'errors', 'skipped'))
    target.mkdir()
    for name in ('result.json', 'source-hashes.json', 'maven.log'): shutil.copy2(folder / name, target / name)
    with zipfile.ZipFile(target / 'reports.zip', 'x', zipfile.ZIP_DEFLATED) as archive:
        for path in reports: archive.write(path, path.relative_to(folder / 'reports').as_posix())
    report_count += len(reports)
assert report_count == 212
for jdk in ('21', '25'):
    rows = [row for row in matrix['batches'] if row['jdk'] == jdk]
    assert len(rows) == 4 and sum(row['tests']['tests'] for row in rows) == 903
    assert sum(row['reports'] for row in rows) == 104
for label, name, expected in (('focused-21a', 'source.zip', inputs), ('before-21', 'before-source.zip', before_inputs)):
    with zipfile.ZipFile(out / name, 'x', zipfile.ZIP_DEFLATED) as archive:
        for filename, digest in expected.items():
            path = work / label / 'source' / filename
            assert sha(path) == digest
            archive.write(path, filename)
for name in ('matrix.py', 'matrix.json', 'validate.py', 'run_when_available.py', 'archive.py', 'verify.py',
             'admission.jsonl', 'checks.json', 'check-0.log', 'implementation.json'):
    shutil.copy2(work / name, out / name)
summary = {
    'recordedAt': datetime.now(timezone.utc).isoformat(), 'baseCommit': implementation['baseCommit'],
    'change': 'Bound receipt admission per player UUID, local console and shared RCON origin to8 slots, within32 global slots per service. Admission and reservation share one lock; reconnect cannot reset accounting or read prior-session private receipts.',
    'newTests': 7, 'focused': {'tests': 65, 'reports': 3}, 'java': matrix['java'],
    'oldImplementation': {'tests': 4, 'failures': 4, 'errors': 0, 'skipped': 0, 'exitCode': 1,
                          'scope': 'Selected only the first four new quota regressions. The archived test snapshot has an earlier, unselected concurrency test; no old-code concurrency failure is claimed.'},
    'archivedReports': report_count, 'sourceInputs': len(inputs), 'trackedSourceInputs': len(inputs),
    'exactTestCasesMatchAcrossJdks': True, 'completeDefaultSuiteSourceInventory': True,
    'sourceSha256': implementation['files'],
    'limits': [
        'Five base modules only. Real temporary storage and actual PersistentWorker, strict Bukkit scheduler/sender proxies; no server, RCON service, optional profiles, candidate or acceptance run.',
        'Every player UUID has8 slots, local console has8 and all RCON invocations share8. Import and publisher services have independent32-slot global capacities.',
        'Queued, running, cancelled and completed retained receipts all consume quota. Delivery or polling does not release it; finished receipts expire individually after60s. Running storage never expires out of its slot.',
        'This limits a single caller occupying every global slot; it provides no strict scheduling fairness or disk latency guarantee.',
        'A reconnect shares its UUID quota but cannot claim a receipt bound to the previous Player connection. RCON receipt authorization continues to require random token possession and current permission.',
        'Permission remains a snapshot before storage entry. Entered writes may commit after cancellation or shutdown; the actual outcome is retained.',
        'Fresh serial192MiB JVM batches require1000MiB physical/commit headroom,256MiB disk and no other Java at admission. Failed admission checks are not test runs.',
        'Module boundary check passed. Python and Node production files were unchanged and their earlier suites were not rerun.',
    ],
}
(out / 'summary.json').write_text(json.dumps(summary, indent=2, ensure_ascii=False) + '\n', encoding='utf-8')
manifest = {path.relative_to(out).as_posix(): {'sha256': sha(path), 'bytes': path.stat().st_size}
            for path in sorted(out.rglob('*')) if path.is_file()}
(out / 'manifest.json').write_text(json.dumps(manifest, indent=2) + '\n', encoding='utf-8')
print(json.dumps({'files': len(manifest), 'reports': report_count, 'sourceInputs': len(inputs), 'java': matrix['java']}))
