from collections import Counter
from datetime import datetime, timezone
from pathlib import Path
import json
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile

root = Path(__file__).resolve().parents[2]
work = Path(__file__).resolve().parent
sys.path.insert(0, str(root / 'scripts'))
import build_release_candidate as builder
def read(path): return json.loads(path.read_text(encoding='utf-8-sig'))
def save(path, value): path.write_text(json.dumps(value, indent=2) + '\n')
def cases(suite): return Counter((c.get('classname'), c.get('name')) for c in suite.findall('testcase'))
def reports(directory):
    out = {}
    for path in directory.rglob('TEST-*.xml'):
        suite = ET.parse(path).getroot(); name = suite.get('name'); assert name not in out
        out[name] = suite
    return out

inventory = read(work / 'inventory.json')
inputs = read(work / 'runtime-21.json')['sourceInputs']
assert inputs == read(work / 'runtime-25.json')['sourceInputs'] == builder.build_input_hashes(root, tuple(builder.PROFILES))
baseline = Counter(tuple(c) for c in read(work/'baseline.json')['cases'])
assert sum(baseline.values()) == 1389
summary = dict(passed=False, startedAt=datetime.now(timezone.utc).isoformat(), sourceInputs=len(inputs),
    purpose='Complete current all-profile unit coverage using both fresh JDK compilations. Reuse each JDK focused221 run; remaining1216 cases use four serial JVMs onJDK21 and eight onJDK25 after splitting its interrupted operations batch. No candidate/server work.',
    testSourceInventory=inventory['testSourceInventory'], batches=[], java={})
all_cases = {}
for jdk in ('21', '25'):
    selected = work / f'final-{jdk}'
    seen = Counter(); names = set(); totals = dict(tests=0, failures=0, errors=0, skipped=0)
    rows = [(f'final-{jdk}', selected, inventory['focusedClasses'], 'Maven with fresh JDK' + jdk + ' compilation')]
    for group, group_names in inventory['remainingGroups'].items():
        if jdk == '25' and group == 'operations':
            subsets = {
                'design': [n for n in group_names if '.design.' in n and not n.endswith(('PublisherHistoryMigrationTest', 'PublisherTrustLifecycleTest'))],
                'runtime': [n for n in group_names if '.runtime.' in n],
                'settlement': [n for n in group_names if '.settlement.' in n],
                'trust-lifecycle': [n for n in group_names if n.endswith('PublisherTrustLifecycleTest')],
                'trust-history': [n for n in group_names if n.endswith('PublisherHistoryMigrationTest')],
            }
            assert sorted(n for names in subsets.values() for n in names) == sorted(group_names)
            for part, subset_names in subsets.items():
                label = 'java25-operations-' + part
                rows.append((label, work / label, subset_names, 'JUnit Console;fresh JDK25 compilation;96MiBheap split batch'))
            continue
        label = f'java{jdk}-{group}'
        if label == 'java21-gameplay': label += '-retry'
        if label == 'java25-operations': label += '-retry'
        rows.append((label, work / label, group_names, 'JUnit Console on fresh JDK' + jdk + ' compilation'))
    for label, folder, wanted, mode in rows:
        if not (folder / 'result.json').exists():
            runner = 'direct-small.py' if label.startswith('java25-operations-') else 'direct.py'
            command = [sys.executable, str(work / runner), '--label', label, '--jdk', jdk, '--test', ','.join(wanted)]
            command.extend(['--stack-kib', '512'])
            save(work / 'matrix.json', summary)
            completed = subprocess.run(command, cwd=root)
            if completed.returncode:
                summary['pendingBatch'] = dict(label=label, runnerExitCode=completed.returncode,
                    notStarted=not (folder / 'result.json').exists())
                save(work / 'matrix.json', summary)
                raise SystemExit(completed.returncode)
        result = read(folder / 'result.json'); assert result['passed'] and result['exitCode'] == 0, label
        assert read(folder / 'source-hashes.json') == inputs
        current = reports(folder / 'reports'); assert set(current) == set(wanted)
        batch_totals = {key: 0 for key in totals}
        for name, suite in current.items():
            assert name not in names; names.add(name); seen.update(cases(suite))
            for key in batch_totals: batch_totals[key] += int(suite.get(key, '0'))
        assert result['tests'] == batch_totals
        for key in totals: totals[key] += batch_totals[key]
        summary['batches'].append(dict(label=label, source=folder.relative_to(root).as_posix(), jdk=jdk,
            tests=batch_totals, reports=len(current), originalReports=result.get('rawReports', result['reports']),
            executionMode=mode, classNames=wanted))
        save(work / 'matrix.json', summary)
        print(json.dumps(dict(label=label, passed=True, tests=batch_totals['tests'], reports=len(current))), flush=True)
    assert names == set(inventory['testSourceInventory']) and len(names) == 130
    assert totals == dict(tests=1437, failures=0, errors=0, skipped=0)
    assert baseline <= seen and sum((seen - baseline).values()) == 48
    assert all(n == 1 for n in seen.values())
    assert all(c[0].startswith('dev.stargenesis.paper.integration.') for c in seen-baseline)
    summary['java'][jdk] = dict(passed=True, tests=totals, reports=len(names), previousCasesPreserved=1389,
        validation='All default and optional cases on independently compiled JDK' + jdk + ' release21 classes; one Maven batch and ' + str(len(rows)-1) + ' direct JUnit batches')
    all_cases[jdk] = seen
    save(work / 'matrix.json', summary)
assert all_cases['21'] == all_cases['25'] and builder.build_input_hashes(root, tuple(builder.PROFILES)) == inputs
summary.update(passed=True, endedAt=datetime.now(timezone.utc).isoformat(), exactTestCasesMatchAcrossJdks=True,
    completeAllProfileSuiteSourceInventory=True, sourceUnchanged=True)
save(work / 'matrix.json', summary)
print(json.dumps(dict(passed=True, java=summary['java'], sourceInputs=len(inputs))), flush=True)
