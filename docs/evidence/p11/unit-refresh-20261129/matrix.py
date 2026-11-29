from collections import Counter
from datetime import datetime, timezone
from pathlib import Path
import json, subprocess, sys, time, xml.etree.ElementTree as ET
sys.dont_write_bytecode = True
root = Path(__file__).resolve().parents[2]
work = Path(__file__).resolve().parent
sys.path.insert(0, str(root / 'scripts'))
import build_release_candidate as builder
read = lambda p: json.loads(p.read_text(encoding='utf-8-sig'))
save = lambda p, v: p.write_text(json.dumps(v, indent=2) + '\n')
inventory = read(work / 'inventory.json')
inputs = read(work / 'runtime-21.json')['sourceInputs']
assert inputs == read(work / 'runtime-25.json')['sourceInputs'] == builder.build_input_hashes(root, tuple(builder.PROFILES))
baseline = Counter(tuple(c) for c in read(work / 'baseline.json')['cases'])
summary = dict(passed=False, startedAt=datetime.now(timezone.utc).isoformat(), sourceInputs=len(inputs),
    baseCommit=read(work / 'base.json')['baseCommit'], batches=[], java={},
    purpose='All current unit classes on each JDK fresh eight-module compilation.68 current P6 cases reused;1500 remaining cases newly run in25 serial processes perJDK. No package/candidate/server/acceptance.')
all_cases = {}
for jdk in ('21', '25'):
    totals = dict(tests=0, failures=0, errors=0, skipped=0)
    seen = Counter(); names = set()
    rows = [('factory-final-' + jdk, root / f'.work/factory-storage-admission/final-{jdk}', inventory['focusedClasses'], None)]
    rows += [('java' + jdk + '-' + group, work / ('java' + jdk + '-' + group), subset, group)
             for group, subset in inventory['remainingGroups'].items()]
    for label, folder, wanted, group in rows:
        if not (folder / 'result.json').exists():
            assert group is not None
            deadline = time.monotonic() + 1800
            while True:
                summary['pendingBatch'] = label
                save(work / 'matrix.json', summary)
                command = [sys.executable, str(work / 'direct.py'), '--jdk', jdk, '--batch', group]
                completed = subprocess.run(command, cwd=root)
                if completed.returncode != 2 or time.monotonic() >= deadline: break
                assert not folder.exists(), 'Only not-started resource admission may retry'
                print(json.dumps(dict(resourceDeferral=True, label=label)), flush=True)
                time.sleep(5)
            if completed.returncode:
                summary['stoppedBatch'] = dict(label=label, exitCode=completed.returncode, notStarted=not folder.exists())
                save(work / 'matrix.json', summary)
                raise SystemExit(completed.returncode)
        result = read(folder / 'result.json')
        assert result['passed'] and result['exitCode'] == 0, 'Preserve unsuccessful started batch: ' + label
        assert read(folder / 'source-hashes.json') == inputs
        suites = [ET.parse(p).getroot() for p in sorted((folder / 'reports').rglob('TEST-*.xml'))]
        assert {s.get('name') for s in suites} == set(wanted)
        batch_totals = {k:sum(int(s.get(k, '0')) for s in suites) for k in totals}
        assert result['tests'] == batch_totals
        for suite in suites:
            name = suite.get('name'); assert name not in names; names.add(name)
            seen.update((c.get('classname'), c.get('name')) for c in suite.findall('testcase'))
        for key in totals: totals[key] += batch_totals[key]
        summary['batches'].append(dict(label=label, source=folder.relative_to(root).as_posix(), jdk=jdk,
            tests=batch_totals, reports=len(suites), originalReports=result.get('rawReports', result['reports']),
            classNames=wanted, executionMode='Current Maven compilation/focused results' if group is None else 'Serial JUnit Console'))
        summary.pop('pendingBatch', None)
        save(work / 'matrix.json', summary)
        print(json.dumps(dict(completed=label, tests=batch_totals['tests'], totalThisJdk=totals['tests'])), flush=True)
    assert names == set(inventory['testSourceInventory']) and len(names) == 134
    assert totals == dict(tests=1568, failures=0, errors=0, skipped=0)
    assert baseline <= seen and sum((seen - baseline).values()) == 131 and all(n == 1 for n in seen.values())
    summary['java'][jdk] = dict(passed=True, tests=totals, reports=len(names), previousCasesPreserved=1437, additionalCases=131)
    all_cases[jdk] = seen
    save(work / 'matrix.json', summary)
assert all_cases['21'] == all_cases['25'] and builder.build_input_hashes(root, tuple(builder.PROFILES)) == inputs
summary.update(passed=True, endedAt=datetime.now(timezone.utc).isoformat(), exactTestCasesMatchAcrossJdks=True,
    completeAllProfileSuiteSourceInventory=True, sourceUnchanged=True)
save(work / 'matrix.json', summary)
print(json.dumps(dict(passed=True, java=summary['java'], sourceInputs=len(inputs))), flush=True)
