from collections import Counter
from pathlib import Path
import hashlib
import json
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile

root = Path(__file__).resolve().parents[2]
folder = root / 'docs/evidence/p10/trust-history'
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
inputs = read(folder / 'focused-21b/source-hashes.json')
before_inputs = read(folder / 'before-21/source-hashes.json')
intermediate_inputs = read(folder / 'focused-21a/source-hashes.json')
for name, expected in (('source.zip', inputs), ('before-source.zip', before_inputs), ('intermediate-source.zip', intermediate_inputs)):
    with zipfile.ZipFile(folder / name) as archive:
        assert len(archive.namelist()) == len(set(archive.namelist())) == len(expected) == 316
        assert {entry: sha(archive.read(entry)) for entry in archive.namelist()} == expected
assert all(sha((root / name).read_bytes()) == value for name, value in inputs.items())
reports = 0
original_reports = 0
derived_reports = 0
observed = {}
for jdk in ('21', '25'):
    cases, suites = Counter(), set()
    for batch in (row for row in matrix['batches'] if row['jdk'] == jdk):
        location = folder / Path(batch['result']).parent
        result = read(location / 'result.json')
        assert result['passed'] and result['exitCode'] == 0 and result['sourceUnchanged']
        assert read(location / 'source-hashes.json') == inputs
        totals = dict(tests=0, failures=0, errors=0, skipped=0)
        batch_cases = {}
        with zipfile.ZipFile(location / 'reports.zip') as archive:
            assert len(archive.namelist()) == result['reports']
            for name in archive.namelist():
                suite = ET.fromstring(archive.read(name))
                assert suite.get('name') not in suites
                suites.add(suite.get('name'))
                cases.update((case.get('classname'), case.get('name')) for case in suite.findall('testcase'))
                for case in suite.findall('testcase'):
                    identity = (case.get('classname'),case.get('name'))
                    assert identity not in batch_cases
                    batch_cases[identity] = ET.tostring(case)
                for key in totals: totals[key] += int(suite.get(key, '0'))
            reports += len(archive.namelist())
        assert totals == batch['tests'] == result['tests']
        assert not any(totals[key] for key in ('failures', 'errors', 'skipped'))
        if 'executionMode' in result:
            assert result['compiledRuntimeSha256'] == sha((folder/result.get('compiledRuntimeFile','compiled-runtime.json')).read_bytes())
            assert result['compiledOutputsUnchanged'] and result['dependenciesUnchanged']
            raw_cases = {}
            raw_totals = dict(tests=0, failures=0, errors=0, skipped=0)
            with zipfile.ZipFile(location/'raw-reports.zip') as archive:
                assert len(archive.namelist()) == result['rawReports'] == 1
                original_reports += len(archive.namelist())
                for entry in archive.namelist():
                    suite = ET.fromstring(archive.read(entry))
                    for key in raw_totals: raw_totals[key] += int(suite.get(key,'0'))
                    for case in suite.findall('testcase'):
                        if case.get('name').endswith('()'): case.set('name',case.get('name')[:-2])
                        identity = (case.get('classname'),case.get('name'))
                        assert identity not in raw_cases
                        raw_cases[identity] = ET.tostring(case)
            assert raw_totals == totals and raw_cases == batch_cases
            derived_reports += result['reports']
        else:
            original_reports += result['reports']
    assert len(cases) == sum(cases.values()) == 917 and len(suites) == 105
    assert suites == set(matrix['testSourceInventory'])
    observed[jdk] = cases
assert observed['21'] == observed['25']
for label, expected_totals, expected_reports in (
        ('before-21', dict(tests=1, failures=1, errors=0, skipped=0), 1),
        ('focused-21a', dict(tests=116, failures=1, errors=0, skipped=0), 10),
        ('focused-21b', dict(tests=1, failures=0, errors=0, skipped=0), 1)):
    totals = dict(tests=0, failures=0, errors=0, skipped=0)
    with zipfile.ZipFile(folder / label / 'reports.zip') as archive:
        assert len(archive.namelist()) == expected_reports
        for name in archive.namelist():
            suite = ET.fromstring(archive.read(name))
            for key in totals: totals[key] += int(suite.get(key, '0'))
            for case in suite.findall('testcase'):
                assert (case.get('classname'), case.get('name')) in observed['21']
        reports += len(archive.namelist())
        original_reports += len(archive.namelist())
    assert totals == expected_totals == read(folder / label / 'result.json')['tests']
assert reports == summary['archivedSuiteReports'] == 222
assert original_reports == summary['archivedOriginalReports'] == 75
assert derived_reports == summary['derivedSuiteReports'] == 153
compiled = read(folder/'compiled-runtime.json')
assert compiled['sourceInputs'] == inputs
assert len(compiled['compiledOutputs']) == 589
assert compiled['compilerLogSha256'] == sha((folder/'focused-21b/maven.log').read_bytes())
with zipfile.ZipFile(folder/'compiled-outputs.zip') as archive:
    assert len(archive.namelist()) == len(set(archive.namelist())) == 589
    assert {name:sha(archive.read(name)) for name in archive.namelist()} == compiled['compiledOutputs']
core = read(folder/'core-runtime.json')
assert core['baseProvenanceSha256'] == sha((folder/'compiled-runtime.json').read_bytes())
assert core['sourceInputs'] == inputs and core['compiledOutputs'] == compiled['compiledOutputs']
assert len(core['additionalCoreTestDependencies']) == 4
assert set(core['classpath']) - set(compiled['classpath']) == set(core['additionalCoreTestDependencies'])
assert core['dependencySha256'].items() >= compiled['dependencySha256'].items()
with zipfile.ZipFile(folder/'java21-core/reports.zip') as archive:
    for name, digest in core['coreMavenReportSha256'].items():
        assert sha(archive.read(name.removeprefix('java21-core/reports/'))) == digest
failed = folder/'java25-core'
assert not read(failed/'result.json')['passed']
assert read(failed/'source-hashes.json') == inputs
assert 'NoClassDefFoundError: com/networknt/schema/JsonSchema' in (failed/'junit.log').read_text(encoding='utf-8')
previous = root / 'docs/evidence/p10/command-quota'
old_cases = Counter()
for batch in (row for row in read(previous / 'matrix.json')['batches'] if row['jdk'] == '21'):
    with zipfile.ZipFile(previous / Path(batch['result']).parent / 'reports.zip') as archive:
        for name in archive.namelist():
            old_cases.update((case.get('classname'), case.get('name')) for case in ET.fromstring(archive.read(name)).findall('testcase'))
assert sum(old_cases.values()) == 903 and old_cases <= observed['21']
assert sum((observed['21'] - old_cases).values()) == summary['newTests'] == 14
for name, expected in summary['sourceSha256'].items():
    data = (root / name).read_bytes()
    assert sha(data) == expected
    if '--staged' in sys.argv:
        staged = subprocess.check_output(['git', 'show', ':' + name], cwd=root)
        assert staged.replace(b'\r\n', b'\n') == data.replace(b'\r\n', b'\n'), name
print(json.dumps({'passed': True, 'files': len(manifest), 'suiteReports': reports, 'originalReports':original_reports, 'testsPerJdk': 917, 'sourceInputs': len(inputs)}))
