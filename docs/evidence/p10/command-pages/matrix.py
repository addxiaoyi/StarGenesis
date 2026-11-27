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
    found = {}
    for path in directory.rglob('TEST-*.xml'):
        suite = ET.parse(path).getroot()
        assert suite.get('name') not in found
        found[suite.get('name')] = suite
    return found

focused = read(work / 'focused-21/result.json')
assert focused['passed']
inputs = read(work / 'focused-21/source-hashes.json')
assert inputs == builder.build_input_hashes(root)
inventory = {}
for module in builder.selected_modules(()):
    for path in (root / module / 'src/test/java').rglob('*.java'):
        if not (path.stem.startswith('Test') or path.stem.endswith(('Test', 'Tests', 'TestCase'))): continue
        package = re.search(r'^package\s+([^;]+);', path.read_text(encoding='utf-8'), re.M).group(1)
        name = package + '.' + path.stem
        assert name not in inventory
        inventory[name] = path.relative_to(root).as_posix()

baseline = {}
previous = root / 'docs/evidence/p10/import-concurrency'
previous_matrix = read(previous / 'matrix.json')
assert previous_matrix['passed']
for batch in (row for row in previous_matrix['batches'] if row['jdk'] == '21'):
    with zipfile.ZipFile(previous / Path(batch['result']).parent / 'reports.zip') as archive:
        for name in archive.namelist():
            suite = ET.fromstring(archive.read(name))
            assert suite.get('name') not in baseline
            baseline[suite.get('name')] = cases(suite)
new_names = {'dev.stargenesis.paper.design.PublisherTrustControllerTest': 16,
             'dev.stargenesis.paper.design.DesignImportControllerTest': 17}
assert set(inventory) == set(baseline) | set(new_names)
expected = dict(baseline)
for new_name, count in new_names.items():
    new_source = (root / inventory[new_name]).read_text(encoding='utf-8')
    new_methods = re.findall(r'@Test\s+void\s+(\w+)\s*\(', new_source)
    assert len(new_methods) == count and len(set(new_methods)) == count
    expected[new_name] = Counter((new_name, method) for method in new_methods)
    assert cases(reports(work / 'focused-21/reports')[new_name]) == expected[new_name]
groups = {name: [] for name in ('core', 'gameplay', 'communication', 'operations')}
for name in sorted(inventory):
    if not name.startswith('dev.stargenesis.paper.'): group = 'core'
    elif name.split('.')[3] in ('arena', 'blueprint', 'program', 'lab') or name.endswith('LabPersistenceTest'): group = 'gameplay'
    elif name.split('.')[3] in ('communication', 'ecology', 'factory'): group = 'communication'
    else: group = 'operations'
    groups[group].append(name)

summary = dict(schemaVersion=1, startedAt=datetime.now(timezone.utc).isoformat(), passed=False,
               purpose='Fresh serial 192 MiB batches on Java21 and Java25; all current default-suite source files covered. Existing testcase identities checked against prior passing Java21 reports;33 new command cases derived from current source.',
               sourceInputs=len(inputs), testSourceInventory=inventory, batches=[], java={})
output = work / 'matrix.json'
output.write_text(json.dumps(summary, indent=2) + '\n')
all_cases = {}
for jdk in ('21', '25'):
    observed = Counter()
    observed_suites = set()
    totals = dict(tests=0, failures=0, errors=0, skipped=0)
    for group, names in groups.items():
        label = 'java' + jdk + '-' + group
        result_path = work / label / 'result.json'
        if not result_path.exists():
            command = [sys.executable, str(work / 'run_when_available.py'), '--label', label, '--jdk', jdk,
                       '--minimum-headroom', '1000', '--test', ','.join(names)]
            completed = subprocess.run(command, cwd=root, stdout=subprocess.DEVNULL)
            if completed.returncode: raise SystemExit(completed.returncode)
        result = read(result_path)
        assert result['passed'] and result['exitCode'] == 0, label
        assert read(work / label / 'source-hashes.json') == inputs, label
        actual = reports(work / label / 'reports')
        assert set(actual) == set(names), (label, set(actual) ^ set(names))
        for name, suite in actual.items():
            assert name not in observed_suites
            assert cases(suite) == expected[name], (label, name)
            observed.update(cases(suite))
            observed_suites.add(name)
        for key in totals: totals[key] += result['tests'][key]
        summary['batches'].append(dict(result=label + '/result.json', jdk=jdk, reports=result['reports'],
                                      tests=result['tests'], classNames=names, exactTestCasesMatchExpected=True))
        output.write_text(json.dumps(summary, indent=2) + '\n')
        print(json.dumps(dict(batch=label, passed=True, tests=result['tests']['tests'], reports=len(actual))), flush=True)
    assert observed_suites == set(inventory) and sum(observed.values()) == totals['tests']
    assert totals == dict(tests=871, failures=0, errors=0, skipped=0)
    summary['java'][jdk] = dict(tests=totals, reports=len(observed_suites), passed=True)
    all_cases[jdk] = observed
assert all_cases['21'] == all_cases['25']
assert builder.build_input_hashes(root) == inputs
summary.update(passed=True, endedAt=datetime.now(timezone.utc).isoformat(), sourceUnchanged=True,
               exactTestCasesMatchAcrossJdks=True, completeDefaultSuiteSourceInventory=True)
output.write_text(json.dumps(summary, indent=2) + '\n')
print(json.dumps(dict(passed=True, java=summary['java'], sourceInputs=len(inputs))), flush=True)
