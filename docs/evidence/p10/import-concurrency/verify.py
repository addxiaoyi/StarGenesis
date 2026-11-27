from collections import Counter
from pathlib import Path
import hashlib
import json
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile

root = Path(__file__).resolve().parents[2]
folder = root / 'docs/evidence/p10/import-concurrency'
def read(path): return json.loads(path.read_text(encoding='utf-8-sig'))
def sha(data): return hashlib.sha256(data).hexdigest()
manifest = read(folder / 'manifest.json')['files']
assert {path.relative_to(folder).as_posix() for path in folder.rglob('*') if path.is_file()} == set(manifest) | {'manifest.json'}
for name, row in manifest.items():
    data = (folder / name).read_bytes()
    assert len(data) == row['bytes'] and sha(data) == row['sha256'], name
summary = read(folder / 'summary.json')
matrix = read(folder / 'matrix.json')
assert summary['unitChecksPassed'] and not summary['phaseGatesPassed'] and summary['newTests'] == 12
assert matrix['passed'] and matrix['sourceUnchanged'] and matrix['completeDefaultSuiteSourceInventory']
assert matrix['java'] == summary['java']
labels = ['before-21', 'before-corrected-21', 'focused-21', 'focused-current-21'] + [Path(row['result']).parts[0] for row in matrix['batches']]
identities = {}
suites = {}
report_count = 0
for label in labels:
    result = read(folder / label / 'result.json')
    with zipfile.ZipFile(folder / label / 'reports.zip') as archive:
        names = archive.namelist()
        assert len(names) == len(set(names)) == result['reports']
        parsed = [ET.fromstring(archive.read(name)) for name in names]
        assert {key: sum(int(suite.get(key, '0')) for suite in parsed)
                for key in ('tests', 'failures', 'errors', 'skipped')} == result['tests']
        identities[label] = Counter((case.get('classname'), case.get('name')) for suite in parsed for case in suite.findall('testcase'))
        suites[label] = {suite.get('name') for suite in parsed}
        report_count += len(names)
    hashes = read(folder / label / 'source-hashes.json')
    with zipfile.ZipFile(folder / label / 'sources.zip') as archive:
        assert len(archive.namelist()) == len(hashes) and set(archive.namelist()) == set(hashes)
        for name, expected in hashes.items():
            assert sha(archive.read(name)) == expected, (label, name)
            if result['passed'] and label != 'focused-21': assert sha((root / name).read_bytes()) == expected, name
    if label == 'focused-21':
        current = read(folder / 'focused-current-21/source-hashes.json')
        assert set(hashes) == set(current) and {name for name in current if hashes[name] != current[name]} == {'.gitattributes'}
all_cases = {}
for jdk in ('21', '25'):
    observed = Counter()
    observed_suites = set()
    totals = dict(tests=0, failures=0, errors=0, skipped=0)
    for batch in (row for row in matrix['batches'] if row['jdk'] == jdk):
        label = Path(batch['result']).parts[0]
        result = read(folder / batch['result'])
        assert result['passed'] and result['exitCode'] == 0
        assert batch['tests'] == result['tests'] and batch['reports'] == result['reports']
        assert not (set(observed) & set(identities[label])) and not (observed_suites & suites[label])
        assert set(batch['classNames']) == suites[label]
        observed.update(identities[label]); observed_suites.update(suites[label])
        for key in totals: totals[key] += result['tests'][key]
    assert observed_suites == set(matrix['testSourceInventory'])
    assert sum(observed.values()) == 838 and len(observed_suites) == 101
    assert summary['java'][jdk]['tests'] == totals == dict(tests=838, failures=0, errors=0, skipped=0)
    all_cases[jdk] = observed
assert all_cases['21'] == all_cases['25']
assert report_count == summary['archivedReports']
historical = summary['historicalDiagnosticInputs']
assert set(historical) == {'stargenesis-paper/hs_err_pid23208.log', 'stargenesis-sim/hs_err_pid18784.log'}
previous_inputs = read(root / 'docs/evidence/p9/diagnostic-worker/full-21/source-hashes.json')
assert all(previous_inputs[name] == value == sha((root / name).read_bytes()) for name, value in historical.items())
with zipfile.ZipFile(folder / 'compression.zip') as archive:
    compression = json.loads(archive.read('compression.json'))
    assert compression['passed'] and summary['resourceRecovery']['files'] == sum(row['files'] for row in compression['folders'])
    for row in compression['folders']:
        for name, expected in row['hashes'].items(): assert sha((root / row['path'] / name).read_bytes()) == expected
if '--staged' in sys.argv:
    for name in [*manifest, 'manifest.json']:
        assert subprocess.check_output(['git', 'show', ':docs/evidence/p10/import-concurrency/' + name], cwd=root) == (folder / name).read_bytes(), name
    for name in summary['implementation']:
        assert subprocess.check_output(['git', 'show', ':' + name], cwd=root) == (root / name).read_bytes(), name
    staged_files = subprocess.check_output(['git', 'ls-files', '--stage', '-z'], cwd=root).split(b'\0')
    staged = {}
    for entry in staged_files:
        if not entry: continue
        metadata, name = entry.split(b'\t', 1)
        mode, oid, stage = metadata.split()
        assert stage == b'0'
        staged[name.decode()] = oid.decode()
    current_inputs = read(folder / 'focused-current-21/source-hashes.json')
    # Account for declared Git line-ending filters (notably mvnw.cmd) when checking the index.
    names = [name for name in current_inputs if name not in historical]
    assert len(names) == summary['trackedSourceInputs'] == 309
    assert all(name not in staged for name in historical)
    clean_hashes = subprocess.check_output(['git', 'hash-object', '--stdin-paths'], cwd=root,
                                          input=('\n'.join(names) + '\n').encode()).decode().splitlines()
    assert len(clean_hashes) == len(names)
    for name, git_hash in zip(names, clean_hashes): assert staged[name] == git_hash, name
print(json.dumps(dict(passed=True, files=len(manifest), reports=report_count, testsPerJdk=838, sourceInputs=summary['sourceInputs'], trackedSourceInputs=summary['trackedSourceInputs'], historicalDiagnosticInputs=len(historical), staged='--staged' in sys.argv)))
