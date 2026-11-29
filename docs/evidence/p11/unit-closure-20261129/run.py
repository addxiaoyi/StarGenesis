"""Complete the current unit matrix using independently compiled, bounded JVM batches."""
from collections import Counter
from datetime import datetime, timezone
from pathlib import Path
import argparse
import hashlib
import json
import os
import sys
import xml.etree.ElementTree as ET
import zipfile

sys.dont_write_bytecode = True
root = Path(__file__).resolve().parents[2]
work = Path(__file__).resolve().parent
sys.path[:0] = [str(root / 'scripts'), str(root / '.work/rc6-build')]
import build_release_candidate as builder
import safety

read = lambda p: json.loads(p.read_text(encoding='utf-8-sig'))
sha = lambda p: hashlib.sha256(p.read_bytes()).hexdigest()
def save(path, value):
    path.write_text(json.dumps(value, indent=2) + '\n', encoding='utf-8')

args = argparse.ArgumentParser()
args.add_argument('--jdk', choices=('21', '25'), required=True)
jdk = args.parse_args().jdk
plan = read(work / 'plan.json')
profiles = tuple(builder.PROFILES)
inputs = plan['sourceHashes']
focused = root / f'.work/lab-command-lifecycle/final-{jdk}'
focused_result = read(focused / 'result.json')
assert focused_result['passed'] and focused_result['exitCode'] == 0
assert focused_result['tests'] == dict(tests=743, failures=0, errors=0, skipped=0)
assert read(focused / 'source-hashes.json') == inputs == builder.build_input_hashes(root, profiles)
source = focused / 'source'
compiled = read(focused / 'compiled-hashes.json')
prior = root / f'docs/evidence/p11/unit-refresh-20261129/runtime-{jdk}.json'
old = read(prior)
dependencies = old['dependencySha256']
assert all(old['sourceInputs'][name] == digest for name, digest in inputs.items() if name.endswith('pom.xml'))
assert all(dependencies[name] == digest for name, digest in read(focused / 'test-dependencies.json').items())
console = Path(old['consoleJar'])
embedded = []
with zipfile.ZipFile(console) as bundle:
    for name in dependencies:
        path = Path(name)
        if path == console or not any(part in path.parts for part in ('junit', 'opentest4j', 'apiguardian')):
            continue
        with zipfile.ZipFile(path) as jar:
            members = [n for n in jar.namelist() if n.endswith('.class') and not n.endswith('module-info.class')]
            assert all(jar.read(n) == bundle.read(n) for n in members)
            embedded.append(dict(jar=name, identicalClasses=len(members)))

def verify_inputs():
    assert builder.build_input_hashes(root, profiles) == inputs
    builder.verify_build_inputs(source, profiles, inputs)
    assert all(sha(source / name) == digest for name, digest in compiled.items())
    assert all(sha(Path(name)) == digest for name, digest in dependencies.items())

verify_inputs()
for name, path in plan['inventory'].items():
    assert path.split('/')[0] + '/target/test-classes/' + name.replace('.', '/') + '.class' in compiled
classpath = [str(source / module / 'target' / leaf) for module in builder.selected_modules(profiles)
             for leaf in ('test-classes', 'classes')]
assert all(Path(p).is_dir() for p in classpath)
runtime = dict(source=str(source), sourceInputs=inputs, compiledOutputs=compiled,
               dependencySha256=dependencies, consoleJar=str(console),
               classpath=[str(console), *classpath, *[p for p in dependencies if p != str(console)]],
               resolvedClasspathMetadata=prior.relative_to(root).as_posix(),
               resolvedClasspathMetadataSha256=sha(prior), embeddedJunitClassEquality=embedded,
               focusedEvidence=f'docs/evidence/p1/command-lifecycle/final-{jdk}',
               focusedResultSha256=sha(focused / 'result.json'))
runtime_file = work / f'runtime-{jdk}.json'
if runtime_file.exists():
    assert read(runtime_file) == runtime
else:
    save(runtime_file, runtime)

normalize = lambda name: name.removesuffix('()')
def inspect_reports(paths, names):
    cases = Counter()
    totals = dict(tests=0, failures=0, errors=0, skipped=0)
    observed = set()
    for path in paths:
        suite = ET.parse(path).getroot()
        entries = suite.findall('testcase')
        assert len(entries) == int(suite.get('tests'))
        for key in totals:
            totals[key] += int(suite.get(key, '0'))
        for key, tag in (('failures', 'failure'), ('errors', 'error'), ('skipped', 'skipped')):
            assert int(suite.get(key, '0')) == sum(c.find(tag) is not None for c in entries)
        for case in entries:
            assert case.get('classname') in names and case.get('name')
            assert not any(case.find(tag) is not None for tag in
                           ('failure', 'error', 'skipped', 'flakyFailure', 'flakyError', 'rerunFailure', 'rerunError'))
            observed.add(case.get('classname'))
            cases[(case.get('classname'), normalize(case.get('name')))] += 1
    assert observed == set(names) and all(n == 1 for n in cases.values())
    assert totals == dict(tests=sum(cases.values()), failures=0, errors=0, skipped=0)
    return totals, cases

expected = Counter(map(tuple, plan['expectedCases']))
totals, cases = inspect_reports(sorted((focused / 'reports').rglob('TEST-*.xml')), plan['focused'])
assert cases == Counter(map(tuple, focused_result['cases']))
summary = dict(passed=False, jdk=jdk, focusedTests=totals['tests'], batches=[],
               sourceInputs=len(inputs), runtimeSha256=sha(runtime_file))
summary_file = work / f'complete-{jdk}.json'
java = root.parent / '.toolchains' / ('jdk-21.0.13.0.2+1' if jdk == '21' else 'jdk-25.0.5.0.2+1') / 'bin/java.exe'
for group, names in plan['remainingGroups'].items():
    label = 'java' + jdk + '-' + group
    out = work / label
    wanted = Counter({pair: n for pair, n in expected.items() if pair[0] in names})
    summary['pendingBatch'] = label
    save(summary_file, summary)
    if not out.exists():
        admission = safety.wait_for_headroom(work, label, minimum_mib=1000, minimum_disk_mib=1024)
        verify_inputs()
        out.mkdir()
        temporary = out / 'temporary'
        temporary.mkdir()
        reports = out / 'reports'
        java_opts = ['-Xms16m', '-Xmx160m', '-Xss512k', '-XX:+UseSerialGC', '-XX:TieredStopAtLevel=1',
                     '-XX:ReservedCodeCacheSize=24m', '-XX:MaxMetaspaceSize=96m', '-XX:CompressedClassSpaceSize=32m',
                     '-XX:ActiveProcessorCount=2', '-Djdk.nio.maxCachedBufferSize=262144', '-ea', '-Dfile.encoding=UTF-8',
                     '-Djava.io.tmpdir=' + str(temporary)]
        command = [str(java), *java_opts, '-cp', ';'.join(runtime['classpath']),
                   'org.junit.platform.console.ConsoleLauncher', 'execute', '--include-engine=junit-jupiter',
                   '--reports-dir=' + str(reports), '--details=summary', '--disable-ansi-colors', '--fail-if-no-tests',
                   '--config=junit.jupiter.execution.parallel.enabled=false', *['--select-class=' + n for n in names]]
        env = os.environ.copy()
        for key in ('JAVA_TOOL_OPTIONS', '_JAVA_OPTIONS', 'JDK_JAVA_OPTIONS', 'MAVEN_OPTS', 'MAVEN_ARGS'):
            env.pop(key, None)
        env.update(TEMP=str(temporary), TMP=str(temporary), JAVA_HOME=str(java.parents[1]))
        result = dict(passed=False, command=command, startedAt=datetime.now(timezone.utc).isoformat(),
                      admission=admission, classes=names, runtimeSha256=sha(runtime_file), sourceHashes=inputs)
        save(out / 'result.json', result)
        with (out / 'junit.log').open('x', encoding='utf-8') as log:
            result.update(safety.run_guarded(command, source / 'stargenesis-paper', env, log,
                                           minimum_mib=384, minimum_disk_mib=256, maximum_seconds=1200))
        result['endedAt'] = datetime.now(timezone.utc).isoformat()
        save(out / 'result.json', result)
        assert result['exitCode'] == 0 and not result['resourceGuard']['aborted'], label
        raw = sorted(reports.glob('TEST-*.xml'))
        assert len(raw) == 1
        batch_totals, actual = inspect_reports(raw, names)
        assert actual == wanted, label
        verify_inputs()
        result.update(passed=True, tests=batch_totals, cases=sorted(actual.elements()),
                      sourceUnchanged=True, compiledUnchanged=True, dependenciesUnchanged=True,
                      reportSha256={p.name:sha(p) for p in raw})
        save(out / 'result.json', result)
    result = read(out / 'result.json')
    assert result['passed'] and result['exitCode'] == 0 and not result['resourceGuard']['aborted'], label
    assert result['runtimeSha256'] == sha(runtime_file) and result['sourceHashes'] == inputs
    raw = sorted((out / 'reports').glob('TEST-*.xml'))
    assert {p.name:sha(p) for p in raw} == result['reportSha256']
    batch_totals, actual = inspect_reports(raw, names)
    assert batch_totals == result['tests'] and actual == wanted == Counter(map(tuple, result['cases']))
    assert not (cases & actual)
    cases.update(actual)
    summary['batches'].append(dict(label=label, tests=batch_totals, classes=names, resultSha256=sha(out / 'result.json')))
    summary.pop('pendingBatch', None)
    save(summary_file, summary)
    print(json.dumps(dict(completed=label, tests=batch_totals['tests'], totalThisJdk=sum(cases.values()))), flush=True)
assert cases == expected
verify_inputs()
summary.update(passed=True, tests=dict(tests=sum(cases.values()), failures=0, errors=0, skipped=0),
               classes=len({pair[0] for pair in cases}), cases=sorted(cases.elements()),
               completedAt=datetime.now(timezone.utc).isoformat())
save(summary_file, summary)
print(json.dumps(dict(jdk=jdk, passed=True, tests=summary['tests'], classes=summary['classes'])), flush=True)
