from datetime import datetime, timezone
from pathlib import Path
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

def read(path): return json.loads(path.read_text(encoding='utf-8'))

destination = root / 'docs/evidence/p9/diagnostics'
assert not destination.exists()
labels = ('focused-21', 'full-21', 'full-25', 'full-21b')
results = {label: read(work / label / 'result.json') for label in labels}
assert all(result['passed'] and result['sourceUnchanged'] for result in results.values())
assert results['focused-21']['tests'] == {'tests': 119, 'failures': 0, 'errors': 0, 'skipped': 0}
assert results['focused-21']['reports'] == 12
assert results['full-21']['tests'] == results['full-21b']['tests'] == results['full-25']['tests'] == {'tests': 743, 'failures': 0, 'errors': 0, 'skipped': 0}
assert results['full-21']['reports'] == results['full-21b']['reports'] == results['full-25']['reports'] == 95
hashes = read(work / 'full-21b/source-hashes.json')
assert hashes == read(work / 'full-25/source-hashes.json') == builder.build_input_hashes(root)
focused_hashes = read(work / 'focused-21/source-hashes.json')
assert {name for name in set(hashes) | set(focused_hashes)
        if hashes.get(name) != focused_hashes.get(name)} == {'.gitattributes', 'stargenesis-paper/src/main/java/dev/stargenesis/paper/StarGenesisPlugin.java'}
for label in labels:
    assert builder.build_input_hashes(work / label / 'source') == read(work / label / 'source-hashes.json')
    reports = list((work / label / 'reports').rglob('TEST-*.xml'))
    assert len(reports) == results[label]['reports']
    totals = {key: sum(int(ET.parse(p).getroot().get(key, '0')) for p in reports)
              for key in ('tests', 'failures', 'errors', 'skipped')}
    assert totals == results[label]['tests']

destination.mkdir(parents=True)
for label in labels:
    target = destination / label
    target.mkdir()
    for name in ('result.json', 'maven.log', 'source-hashes.json'):
        shutil.copy2(work / label / name, target / name)
    with zipfile.ZipFile(target / 'reports.zip', 'x', zipfile.ZIP_DEFLATED) as archive:
        for path in sorted((work / label / 'reports').rglob('TEST-*.xml')):
            archive.write(path, path.relative_to(work / label / 'reports').as_posix())
    with zipfile.ZipFile(target / 'sources.zip', 'x', zipfile.ZIP_DEFLATED) as archive:
        for name in read(work / label / 'source-hashes.json'):
            archive.write(work / label / 'source' / name, name)

for name in ('validate.py', 'continue_matrix.py', 'run_when_available.py', 'archive.py', 'verify.py', 'admission.jsonl'):
    shutil.copy2(work / name, destination / name)
boundary = subprocess.run([sys.executable, 'scripts/check_boundaries.py'], cwd=root, capture_output=True, check=True)
(destination / 'boundaries.log').write_bytes(boundary.stdout + boundary.stderr)
summary = {
    'schemaVersion': 1, 'recordedAt': datetime.now(timezone.utc).isoformat(),
    'sourceHead': subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=root, text=True).strip(),
    'workingTreeIncludedChanges': True, 'unitChecksPassed': True, 'phaseGatesPassed': False,
    'change': 'Add permission-controlled settlement status, snapshot, paginated review history and review-detail commands; inspect a single validated atomic envelope without provider queries or asset mutations.',
    'newTests': 20,
    'java': {version: {'result': label + '/result.json', 'tests': results[label]['tests'],
                       'reports': results[label]['reports']} for version, label in (('21', 'full-21b'), ('25', 'full-25'))},
    'focused': {'result': 'focused-21/result.json', 'tests': 119, 'reports': 12},
    'earlierRun': {'result': 'full-21/result.json', 'note': 'Passed before preserving the existing server probe P9 inactive log marker. Only startup/status text was subsequently adjusted; final sources retested on both JDKs.'},
    'checks': ['Permission denial, revocation, default OP policy and completion before filesystem access',
               'Canonical UUIDs, bounded pages and rejection of mutation commands',
               'Legacy v1/v2 byte preservation and explicit absent binding; bound v3 with all 16 reviews',
               'Atomic file replacement after captured read returns complete old snapshot, next read returns complete new snapshot',
               'Inspection while saga lock is held; no missing-record lock or snapshot creation',
               'Malformed, oversized, identity-mismatched and invalid-root rejection',
               'Review history/detail, recorded evidence labels and bounded sanitized chat output'],
    'scope': 'Local Windows unit tests of all five base modules in isolated source copies; bounded serial offline Maven. Controller tested directly with a CommandSender proxy; plugin registration/routing compiled, not exercised on Paper/Folia.',
    'limits': ['Diagnostics report the persisted snapshot and do not establish current external asset facts or provider trust',
               'No production provider, review authorizer, begin/advance/reconcile/refund/migration entry point was added',
               'Read consistency depends on the existing cooperative atomic-file publication contract; in-place external edits are outside it',
               'Synchronous 64 KiB reads and bounded output are not a disk-latency or throughput guarantee',
               'No optional bridge testing, candidate packaging, SBOM, server run, human or official release acceptance in this batch']
}
(destination / 'summary.json').write_text(json.dumps(summary, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
manifest = {p.relative_to(destination).as_posix(): {'bytes': p.stat().st_size, 'sha256': builder.sha256(p)}
            for p in sorted(destination.rglob('*')) if p.is_file()}
(destination / 'manifest.json').write_text(json.dumps({'files': manifest}, indent=2) + '\n', encoding='utf-8')
print(json.dumps({'files': len(manifest), 'bytes': sum(row['bytes'] for row in manifest.values()), 'summary': summary}, ensure_ascii=False))
