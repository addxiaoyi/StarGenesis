from pathlib import Path
from datetime import datetime, timezone
from collections import Counter
import argparse, hashlib, json, os, shutil, sys
import xml.etree.ElementTree as ET

root = Path(__file__).resolve().parents[2]
work = Path(__file__).resolve().parent
sys.path[:0] = [str(root/'scripts'), str(root/'.work/rc6-build'), str(root/'.work/factory-storage-admission')]
import build_release_candidate as builder
import safety
import dependencies

parser = argparse.ArgumentParser()
parser.add_argument('--label', required=True)
parser.add_argument('--jdk', choices=('21', '25'), required=True)
parser.add_argument('--selection', required=True)
parser.add_argument('--fresh-compiler', action='store_true')
args = parser.parse_args()
out = work/args.label
assert not out.exists()
selection = safety.read(work/args.selection)
profiles = tuple(builder.PROFILES)
inputs = builder.build_input_hashes(root, profiles)
assert inputs == selection['sourceHashes']

def sha(path): return hashlib.sha256(path.read_bytes()).hexdigest()
def save(path, data): path.write_text(json.dumps(data, indent=2)+'\n', encoding='utf-8')

admission = safety.wait_for_headroom(work, args.label, minimum_mib=1000, minimum_disk_mib=1024)
out.mkdir()
provider = dependencies.capture()
save(out/'provider-dependencies.json', provider)
source = out/'source'
builder.copy_build_inputs(root, source, profiles)
builder.verify_build_inputs(source, profiles, inputs)
save(out/'source-hashes.json', inputs)
save(out/'selection.json', selection)
jdk = root.parent/'.toolchains'/('jdk-21.0.13.0.2+1' if args.jdk == '21' else 'jdk-25.0.5.0.2+1')
temporary = out/'temporary'; temporary.mkdir()
env = os.environ.copy()
for key in ('JAVA_TOOL_OPTIONS', '_JAVA_OPTIONS', 'JDK_JAVA_OPTIONS', 'MAVEN_OPTS', 'MAVEN_ARGS'): env.pop(key, None)
env.update(JAVA_HOME=str(jdk), PATH=str(jdk/'bin')+os.pathsep+env.get('PATH', ''), TEMP=str(temporary), TMP=str(temporary))
env['MAVEN_OPTS'] = '-Xms16m -Xmx192m -Xss512k -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -XX:ReservedCodeCacheSize=32m -XX:MaxMetaspaceSize=128m -XX:CompressedClassSpaceSize=32m -XX:ActiveProcessorCount=2 -Djdk.nio.maxCachedBufferSize=262144'
env['JAVA_TOOL_OPTIONS'] = '-Xms8m -Xmx64m -Xss512k -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -XX:ReservedCodeCacheSize=16m -XX:MaxMetaspaceSize=64m -XX:CompressedClassSpaceSize=16m -XX:ActiveProcessorCount=2'
command = [str(source/'mvnw.cmd'), '-B', '-ntp', '-e', '-o', '-DforkCount=0', '-P'+','.join(profiles),
           '-Dtest='+','.join(c.rsplit('.', 1)[-1]+'#'+'+'.join(n for cls,n in selection['cases'] if cls==c) for c in selection['classes']), '-Dsurefire.failIfNoSpecifiedTests=false',
           '-pl', 'stargenesis-helstera,stargenesis-craftengine,stargenesis-cookery', '-am', 'test']
if args.fresh_compiler: command.insert(6, '-Dmaven.compiler.compilerReuseStrategy=alwaysNew')
result = dict(passed=False, startedAt=datetime.now(timezone.utc).isoformat(), command=command, jdk=str(jdk),
              admission=admission, mavenOpts=env['MAVEN_OPTS'], javaToolOptions=env['JAVA_TOOL_OPTIONS'])
save(out/'result.json', result)
with (out/'maven.log').open('x', encoding='utf-8') as log:
    result.update(safety.run_guarded(command, source, env, log, minimum_mib=384, minimum_disk_mib=256, maximum_seconds=1200))
result['endedAt'] = datetime.now(timezone.utc).isoformat()
save(out/'result.json', result)
totals = dict(tests=0, failures=0, errors=0, skipped=0)
cases = Counter(); reported = set(); test_dependencies = {}; malformed = []
reports = sorted(source.glob('stargenesis-*/target/surefire-reports/TEST-*.xml'))
for path in reports:
    destination = out/'reports'/path.relative_to(source)
    destination.parent.mkdir(parents=True, exist_ok=True); shutil.copy2(path, destination)
    suite = ET.parse(path).getroot()
    reported.add(suite.get('name'))
    for key in totals: totals[key] += int(suite.get(key, '0'))
    entries = suite.findall('testcase')
    if len(entries) != int(suite.get('tests', '-1')): malformed.append(str(path))
    for key, tag in (('failures', 'failure'), ('errors', 'error'), ('skipped', 'skipped')):
        if sum(c.find(tag) is not None for c in entries) != int(suite.get(key, '0')): malformed.append(str(path))
    for entry in entries:
        name = entry.get('name'); name = name[:-2] if name.endswith('()') else name
        cases[(entry.get('classname'), name)] += 1
    props = {p.get('name'): p.get('value') for p in suite.find('properties')}
    for name in props['surefire.test.class.path'].split(';'):
        if not name: continue
        path = Path(name); assert path.exists()
        if path.is_file(): test_dependencies[name] = sha(path)
        else: assert path.is_relative_to(source)
save(out/'test-dependencies.json', test_dependencies)
compiled = {p.relative_to(source).as_posix():sha(p) for module in builder.selected_modules(profiles)
            for leaf in ('classes', 'test-classes') for p in (source/module/'target'/leaf).rglob('*') if p.is_file()}
save(out/'compiled-hashes.json', compiled)
result.update(tests=totals, reports=len(reports), cases=sorted(cases.elements()), compiledFiles=len(compiled),
              sourceUnchanged=builder.build_input_hashes(source, profiles)==inputs==builder.build_input_hashes(root, profiles),
              dependenciesUnchanged=dependencies.capture()==provider and all(sha(Path(p))==h for p,h in test_dependencies.items()),
              exactCaseInventory=cases==Counter(tuple(c) for c in selection['cases']),
              exactClassInventory=reported==set(selection['classes']), consistentReports=not malformed)
try:
    builder.verify_build_inputs(source, profiles, inputs); result['noJvmDiagnostics'] = True
except RuntimeError as failure:
    result.update(noJvmDiagnostics=False, inputVerificationError=str(failure))
result['passed'] = (result['exitCode']==0 and totals['tests']>0 and not any(totals[k] for k in ('failures','errors','skipped'))
                    and all(result[k] for k in ('sourceUnchanged','dependenciesUnchanged','exactCaseInventory','exactClassInventory','consistentReports','noJvmDiagnostics'))
                    and not result['resourceGuard']['aborted'])
save(out/'result.json', result)
print(json.dumps(dict(label=args.label, passed=result['passed'], tests=totals, reports=len(reports), exitCode=result['exitCode'])), flush=True)
raise SystemExit(0 if result['passed'] else 1)
