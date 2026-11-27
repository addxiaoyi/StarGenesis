from datetime import datetime, timezone
from pathlib import Path
import argparse
import ctypes
import hashlib
import json
import os
import shutil
import subprocess
import sys
import zipfile

root = Path(__file__).resolve().parents[2]
work = Path(__file__).resolve().parent
sys.path.insert(0, str(root / 'scripts'))
import build_release_candidate as builder

parser = argparse.ArgumentParser()
parser.add_argument('--label', required=True)
args = parser.parse_args()
assert args.label in ('first', 'second')
output = work / args.label
assert not output.exists(), 'Use a fresh attempt'
class MemoryStatus(ctypes.Structure):
    _fields_ = [('length', ctypes.c_ulong), ('load', ctypes.c_ulong),
                ('totalPhysical', ctypes.c_ulonglong), ('availablePhysical', ctypes.c_ulonglong),
                ('totalPageFile', ctypes.c_ulonglong), ('availablePageFile', ctypes.c_ulonglong),
                ('totalVirtual', ctypes.c_ulonglong), ('availableVirtual', ctypes.c_ulonglong),
                ('extendedVirtual', ctypes.c_ulonglong)]
java_count = int(subprocess.check_output(['powershell', '-NoProfile', '-Command',
    '(Get-Process -Name java -ErrorAction SilentlyContinue | Measure-Object).Count'], text=True).strip())
memory = MemoryStatus()
memory.length = ctypes.sizeof(memory)
assert ctypes.windll.kernel32.GlobalMemoryStatusEx(ctypes.byref(memory))
admission = {'at': datetime.now(timezone.utc).isoformat(), 'label': args.label, 'otherJavaProcesses': java_count,
             'physicalMiB': memory.availablePhysical // (1024 * 1024),
             'commitMiB': memory.availablePageFile // (1024 * 1024), 'minimumHeadroomMiB': 1400}
admission['ready'] = java_count == 0 and min(admission['physicalMiB'], admission['commitMiB']) >= 1400
with (work / 'build-admission.jsonl').open('a', encoding='utf-8') as log:
    log.write(json.dumps(admission) + '\n')
if not admission['ready']:
    print(json.dumps(admission))
    raise SystemExit(2)
output.mkdir()
profiles = tuple(builder.PROFILES)
before = output / 'original-inputs'
builder.copy_build_inputs(root, before, profiles)
original = {path.relative_to(before).as_posix(): builder.sha256(path)
            for path in sorted(before.rglob('*')) if path.is_file()}
(output / 'source-hashes.json').write_text(json.dumps(original, indent=2) + '\n')
jdk = root.parent / '.toolchains/jdk-21.0.13.0.2+1'
env = os.environ.copy()
env['JAVA_HOME'] = str(jdk)
env['PATH'] = str(jdk / 'bin') + os.pathsep + env.get('PATH', '')
env['MAVEN_OPTS'] = '-Xms16m -Xmx256m -Xss256k -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -XX:ReservedCodeCacheSize=32m -XX:MaxMetaspaceSize=160m -XX:CompressedClassSpaceSize=32m -XX:ActiveProcessorCount=2 -Djdk.nio.maxCachedBufferSize=262144'
env['JAVA_TOOL_OPTIONS'] = '-Xms8m -Xmx64m -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -XX:ReservedCodeCacheSize=16m -XX:MaxMetaspaceSize=160m -XX:CompressedClassSpaceSize=32m -XX:ActiveProcessorCount=2'
env['PYTHONUTF8'] = '1'
env.pop('MAVEN_ARGS', None)
env.pop('GRADLE_OPTS', None)
version = '4.0.0-rc.6'
builds_before = set((root / '.work').glob(f'release-build-{version}-*'))
command = [sys.executable, str(root / 'scripts/build_release_candidate.py'), '--version', version,
           '--java', str(jdk / 'bin/java.exe'), '--fork-count', '0',
           '--output-directory', str(output / 'candidate'), '--evidence-file', str(output / 'candidate-evidence.json'),
           '--dependency-inputs', str(root / '.work/rc5-build/inputs')]
for profile in profiles:
    command += ['--profile', profile]
result = {'passed': False, 'command': command, 'admission': admission,
          'startedAt': datetime.now(timezone.utc).isoformat(), 'mavenOpts': env['MAVEN_OPTS'],
          'javaToolOptions': env['JAVA_TOOL_OPTIONS'], 'sourceTreeSha256': builder.tree_sha256(before)}
(output / 'attempt.json').write_text(json.dumps(result, indent=2) + '\n')
with (output / 'launch.log').open('x', encoding='utf-8') as log:
    completed = subprocess.run(command, cwd=root, env=env, stdout=log, stderr=subprocess.STDOUT)
result['exitCode'] = completed.returncode
result['endedAt'] = datetime.now(timezone.utc).isoformat()
builds = set((root / '.work').glob(f'release-build-{version}-*')) - builds_before
assert len(builds) == 1
build = builds.pop()
result['buildDirectory'] = str(build)
result['sourceUnchanged'] = builder.build_input_hashes(root, profiles) == original
if completed.returncode == 0:
    evidence = json.loads((output / 'candidate-evidence.json').read_text(encoding='utf-8'))
    assert evidence['tests'] == {'reports': 93, 'tests': 738, 'failures': 0, 'errors': 0, 'skipped': 0}
    assert evidence['profiles'] == list(profiles) and evidence['signed'] is False
    assert evidence['sourceTreeSha256'] == result['sourceTreeSha256']
    assert evidence['inputVerification']['passed'] is True
    assert evidence['inputVerification']['checkedAfter'] == ['dependencyPreparation', 'build']
    builder.verify_build_inputs(build, profiles, evidence['inputVerification']['versionedInputHashes'])
    for module in evidence['modules']:
        destination = output / 'reports' / module
        destination.mkdir(parents=True)
        for report in (build / module / 'target/surefire-reports').glob('TEST-*.xml'):
            shutil.copy2(report, destination / report.name)
    with zipfile.ZipFile(output / 'candidate-sources.zip', 'x', zipfile.ZIP_DEFLATED) as archive:
        for name in original:
            archive.write(before / name, 'before-version/' + name)
            archive.write(build / name, 'built-version/' + name)
    result['passed'] = result['sourceUnchanged']
    result['tests'] = evidence['tests']
(output / 'attempt.json').write_text(json.dumps(result, indent=2) + '\n')
print(json.dumps(result, indent=2))
raise SystemExit(0 if result['passed'] else 1)
