from collections import Counter
from datetime import datetime, timezone
from pathlib import Path
import json
import re
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile

root = Path(__file__).resolve().parents[2]
work = Path(__file__).resolve().parent
sys.path.insert(0, str(root / 'scripts'))
import build_release_candidate as builder

def read(path): return json.loads(path.read_text(encoding='utf-8-sig'))
def cases(suite): return Counter((case.get('classname'), case.get('name')) for case in suite.findall('testcase'))
def reports(directory):
    result = {}
    for path in directory.rglob('TEST-*.xml'):
        suite = ET.parse(path).getroot()
        assert suite.get('name') not in result
        result[suite.get('name')] = suite
    return result

focused_label = 'focused-21b'
assert read(work / focused_label / 'result.json')['passed']
inputs = read(work / focused_label / 'source-hashes.json')
assert inputs == builder.build_input_hashes(root)
inventory = {}
for module in builder.selected_modules(()):
    for path in (root / module / 'src/test/java').rglob('*.java'):
        if not (path.stem.startswith('Test') or path.stem.endswith(('Test', 'Tests', 'TestCase'))): continue
        package = re.search(r'^package\s+([^;]+);', path.read_text(encoding='utf-8'), re.M).group(1)
        name = package + '.' + path.stem
        assert name not in inventory
        inventory[name] = path.relative_to(root).as_posix()

previous = root / 'docs/evidence/p10/command-quota'
baseline = {}
for batch in (row for row in read(previous / 'matrix.json')['batches'] if row['jdk'] == '21'):
    with zipfile.ZipFile(previous / Path(batch['result']).parent / 'reports.zip') as archive:
        for name in archive.namelist():
            suite = ET.fromstring(archive.read(name))
            assert suite.get('name') not in baseline
            baseline[suite.get('name')] = cases(suite)
new_name = 'dev.stargenesis.paper.design.PublisherHistoryMigrationTest'
assert set(inventory) - set(baseline) == {new_name}
assert set(baseline) <= set(inventory)
expected = dict(baseline)
focused = reports(work / 'focused-21a' / 'reports')
intermediate = read(work / 'focused-21a/result.json')
assert intermediate['tests'] == dict(tests=116, failures=1, errors=0, skipped=0)
retry_cases = cases(reports(work / focused_label / 'reports')[new_name])
assert retry_cases == Counter({(new_name, 'concurrentMigrationAndRevocationWaitForTheSameAtomicPublication'):1})
new_cases = 0
for name, count in [('dev.stargenesis.paper.design.DesignCommandRuntimeTest',34),
                    ('dev.stargenesis.paper.design.PublisherTrustControllerTest',19), (new_name,9)]:
    methods = re.findall(r'@Test\s+void\s+(\w+)\s*\(', (root / inventory[name]).read_text(encoding='utf-8'))
    assert len(methods) == len(set(methods)) == count
    expected[name] = Counter((name, method) for method in methods)
    assert baseline.get(name, Counter()) <= expected[name]
    new_cases += sum((expected[name] - baseline.get(name, Counter())).values())
    assert cases(focused[name]) == expected[name]
assert new_cases == 14

groups = {name: [] for name in ('core', 'gameplay', 'communication', 'operations')}
for name in sorted(inventory):
    if not name.startswith('dev.stargenesis.paper.'): group = 'core'
    elif name.split('.')[3] in ('arena', 'blueprint', 'program', 'lab') or name.endswith('LabPersistenceTest'): group = 'gameplay'
    elif name.split('.')[3] in ('communication', 'ecology', 'factory'): group = 'communication'
    else: group = 'operations'
    groups[group].append(name)
summary = dict(schemaVersion=1, startedAt=datetime.now(timezone.utc).isoformat(), passed=False,
               purpose='Complete default inventory and prior case identities plus14 migration cases. Java21 core/gameplay used fresh Maven compilations; remaining batches use JUnit Console1.11.4 with identical verified Java21-compiled outputs on Java21/25. Java25 is runtime validation, not recompilation.',
               sourceInputs=len(inputs), testSourceInventory=inventory, batches=[], java={})
output = work / 'matrix.json'
output.write_text(json.dumps(summary, indent=2) + '\n')
all_cases = {}
for jdk in ('21', '25'):
    observed, suites = Counter(), set()
    totals = dict(tests=0, failures=0, errors=0, skipped=0)
    for group, names in groups.items():
        label = 'java' + jdk + '-' + group
        if jdk == '25' and group == 'core': label += '-retry'
        result_path = work / label / 'result.json'
        if not result_path.exists():
            command = [sys.executable, str(work / 'direct.py'), '--label', label, '--jdk', jdk,
                       '--test', ','.join(names)]
            completed = subprocess.run(command, cwd=root)
            if completed.returncode: raise SystemExit(completed.returncode)
        result = read(result_path)
        assert result['passed'] and result['exitCode'] == 0, label
        assert read(work / label / 'source-hashes.json') == inputs, label
        actual = reports(work / label / 'reports')
        assert set(actual) == set(names), (label, set(actual) ^ set(names))
        for name, suite in actual.items():
            assert name not in suites
            assert cases(suite) == expected[name], (label, name)
            observed.update(cases(suite)); suites.add(name)
        for key in totals: totals[key] += result['tests'][key]
        summary['batches'].append(dict(result=label+'/result.json', jdk=jdk, reports=result['reports'],
                                      tests=result['tests'], classNames=names, exactTestCasesMatchExpected=True,
                                      executionMode=result.get('executionMode','Maven test with fresh Java21 compilation'),
                                      originalReports=result.get('rawReports',result['reports'])))
        output.write_text(json.dumps(summary, indent=2) + '\n')
        print(json.dumps(dict(batch=label, passed=True, tests=result['tests']['tests'], reports=len(actual))), flush=True)
    assert suites == set(inventory) and sum(observed.values()) == totals['tests']
    assert totals == dict(tests=917, failures=0, errors=0, skipped=0)
    summary['java'][jdk] = dict(tests=totals, reports=len(suites), passed=True,
                               validation='Java21 compiled release21 classes; Java21 core/gameplay use Maven and remaining batches use JUnit Console' if jdk=='21' else 'Runtime test compatibility of Java21-compiled release21 classes with JUnit Console; not Java25 compilation')
    all_cases[jdk] = observed
assert all_cases['21'] == all_cases['25']
assert builder.build_input_hashes(root) == inputs
summary.update(passed=True, endedAt=datetime.now(timezone.utc).isoformat(), sourceUnchanged=True,
               exactTestCasesMatchAcrossJdks=True, completeDefaultSuiteSourceInventory=True)
output.write_text(json.dumps(summary, indent=2) + '\n')
print(json.dumps(dict(passed=True, java=summary['java'], sourceInputs=len(inputs))), flush=True)
