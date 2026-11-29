from datetime import datetime, timezone
from pathlib import Path
import argparse, hashlib, json, os, shutil, subprocess, sys, time, xml.etree.ElementTree as ET
sys.dont_write_bytecode = True
root = Path(__file__).resolve().parents[2]
work = Path(__file__).resolve().parent
sys.path[:0] = [str(work), str(root / 'scripts')]
import build_release_candidate as builder
import resources
read = lambda p: json.loads(p.read_text(encoding='utf-8-sig'))
sha = lambda p: hashlib.sha256(p.read_bytes()).hexdigest()
save = lambda p, v: p.write_text(json.dumps(v, indent=2) + '\n')
parser = argparse.ArgumentParser()
parser.add_argument('--jdk', choices=('21', '25'), required=True)
parser.add_argument('--batch', required=True)
args = parser.parse_args()
label = 'java' + args.jdk + '-' + args.batch
out = work / label
assert not out.exists(), 'Preserve every started run: ' + str(out)
inventory = read(work / 'inventory.json')
names = inventory['remainingGroups'][args.batch]
provenance = read(work / f'runtime-{args.jdk}.json')
source = Path(provenance['source'])
inputs = provenance['sourceInputs']
profiles = tuple(builder.PROFILES)
assert builder.build_input_hashes(root, profiles) == inputs
builder.verify_build_inputs(source, profiles, inputs)
for name, digest in provenance['compiledOutputs'].items(): assert sha(source / name) == digest
for name, digest in provenance['dependencySha256'].items(): assert sha(Path(name)) == digest
admission = resources.admission(work, label)
out.mkdir()
temporary = out / 'temporary'; temporary.mkdir()
reports = out / 'raw-reports'
jdk = root.parent / '.toolchains' / ('jdk-21.0.13.0.2+1' if args.jdk == '21' else 'jdk-25.0.5.0.2+1')
java_opts = ['-Xms16m', '-Xmx160m', '-Xss512k', '-XX:+UseSerialGC', '-XX:TieredStopAtLevel=1',
    '-XX:ReservedCodeCacheSize=24m', '-XX:MaxMetaspaceSize=96m', '-XX:CompressedClassSpaceSize=32m',
    '-XX:ActiveProcessorCount=2', '-Djdk.nio.maxCachedBufferSize=262144', '-ea', '-Dfile.encoding=UTF-8',
    '-Djava.io.tmpdir=' + str(temporary)]
env = os.environ.copy()
for key in ('JAVA_TOOL_OPTIONS', '_JAVA_OPTIONS', 'JDK_JAVA_OPTIONS', 'MAVEN_OPTS', 'MAVEN_ARGS'): env.pop(key, None)
env.update(JAVA_HOME=str(jdk), TEMP=str(temporary), TMP=str(temporary))
classpath = ';'.join([provenance['consoleJar'], *provenance['classpath']])
command = [str(jdk / 'bin/java.exe'), *java_opts, '-cp', classpath, 'org.junit.platform.console.ConsoleLauncher', 'execute',
    '--include-engine=junit-jupiter', '--reports-dir=' + str(reports), '--details=summary', '--disable-ansi-colors',
    '--fail-if-no-tests', '--config=junit.jupiter.execution.parallel.enabled=false', *['--select-class=' + n for n in names]]
result = dict(passed=False, startedAt=datetime.now(timezone.utc).isoformat(), command=command,
    jdk=str(jdk), javaOpts=java_opts, admission=admission, cwd=str(source / 'stargenesis-paper'),
    compiledRuntimeFile=f'runtime-{args.jdk}.json', compiledRuntimeSha256=sha(work / f'runtime-{args.jdk}.json'),
    sourceInputs=len(inputs), classes=names, executionMode='JUnit Platform Console1.11.4 on current Maven-compiled release21 classes')
save(out / 'source-hashes.json', inputs); save(out / 'result.json', result)
guard = dict(sampleIntervalSeconds=0.25, minimumAvailableMiB=384, minimumDiskMiB=128, maximumSeconds=1200,
    aborted=False, minimumPhysicalMiB=admission['physicalMiB'], minimumCommitMiB=admission['commitMiB'], minimumFreeDiskMiB=admission['diskMiB'])
with (out / 'junit.log').open('x', encoding='utf-8') as log:
    process = subprocess.Popen(command, cwd=source / 'stargenesis-paper', env=env, stdout=log, stderr=subprocess.STDOUT)
    guard['pid'] = process.pid; started = time.monotonic()
    while process.poll() is None:
        physical, commit = resources.memory(); disk = shutil.disk_usage(work).free // 1048576
        for key, value in (('minimumPhysicalMiB', physical), ('minimumCommitMiB', commit), ('minimumFreeDiskMiB', disk)):
            guard[key] = min(guard[key], value)
        if min(physical, commit) < 384 or disk < 128 or time.monotonic() - started > 1200:
            guard.update(aborted=True, reason='Memory below384MiB,disk below128MiB,or1200second timeout')
            stopped = subprocess.run(['taskkill', '/PID', str(process.pid), '/T', '/F'], stdout=log, stderr=subprocess.STDOUT)
            guard['stopExitCode'] = stopped.returncode
            process.wait(timeout=30); break
        time.sleep(0.25)
result.update(exitCode=process.returncode, endedAt=datetime.now(timezone.utc).isoformat(), resourceGuard=guard)
save(out / 'result.json', result)
raw = sorted(reports.glob('TEST-*.xml'))
if not raw:
    result.update(incomplete=True, rawReports=0, reports=0)
    save(out / 'result.json', result)
    print(json.dumps(dict(label=label, passed=False, incomplete=True, guard=guard)), flush=True)
    raise SystemExit(1)
assert len(raw) == 1
suite = ET.parse(raw[0]).getroot()
totals = {k:int(suite.get(k, '0')) for k in ('tests', 'failures', 'errors', 'skipped')}
groups = {}
for case in suite.findall('testcase'):
    name = case.get('classname'); assert name in names
    if case.get('name').endswith('()'): case.set('name', case.get('name')[:-2])
    groups.setdefault(name, []).append(case)
normalized = out / 'reports'; normalized.mkdir()
for name, cases in groups.items():
    document = ET.Element('testsuite', name=name, tests=str(len(cases)),
        failures=str(sum(c.find('failure') is not None for c in cases)), errors=str(sum(c.find('error') is not None for c in cases)),
        skipped=str(sum(c.find('skipped') is not None for c in cases)), time=str(sum(float(c.get('time', '0')) for c in cases)))
    document.extend(cases)
    ET.ElementTree(document).write(normalized / ('TEST-' + name + '.xml'), encoding='utf-8', xml_declaration=True)
assert set(groups) == set(names) and sum(map(len, groups.values())) == totals['tests']
builder.verify_build_inputs(source, profiles, inputs)
result.update(tests=totals, reports=len(groups), rawReports=len(raw),
    sourceUnchanged=builder.build_input_hashes(root, profiles)==inputs,
    compiledOutputsUnchanged=all(sha(source/n)==h for n,h in provenance['compiledOutputs'].items()),
    dependenciesUnchanged=all(sha(Path(n))==h for n,h in provenance['dependencySha256'].items()))
result['passed'] = process.returncode == 0 and not guard['aborted'] and totals['tests'] > 0 and not any(totals[k] for k in ('failures','errors','skipped')) and all(result[k] for k in ('sourceUnchanged','compiledOutputsUnchanged','dependenciesUnchanged'))
save(out / 'result.json', result)
print(json.dumps(dict(label=label, passed=result['passed'], tests=totals, reports=len(groups))), flush=True)
raise SystemExit(0 if result['passed'] else 1)
