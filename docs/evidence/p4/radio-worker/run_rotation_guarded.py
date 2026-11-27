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

parser = argparse.ArgumentParser()
parser.add_argument('--kind', choices=('paper', 'folia'), required=True)
parser.add_argument('--retry', action='store_true')
args = parser.parse_args()
root = Path(__file__).resolve().parents[2]
work = Path(__file__).resolve().parent
output = work / ('rotation-' + args.kind + '-guarded')
output.mkdir()
plugin = work / 'full-java21/stargenesis-paper-4.0.0-SNAPSHOT.jar'
build = json.loads((work / 'full-java21/result.json').read_text())
assert build['passed'] and build['sourceUnchanged']
assert hashlib.sha256(plugin.read_bytes()).hexdigest() == build['artifacts'][plugin.name]['sha256']
source_hashes = json.loads((work / 'full-java21/source-hashes.json').read_text())
assert all(hashlib.sha256((root / name).read_bytes()).hexdigest() == value
           for name, value in source_hashes.items())
previous = root / '.work/radio-lifecycle-live' / args.kind
server = previous / f'versions/1.21.11/{args.kind}-1.21.11.jar'
java = root.parent / '.toolchains/jdk-21.0.13.0.2+1/bin/java.exe'
node_modules = root.parent / 'SenLuo_Plugin-continue/build/network-client/node_modules'
env = os.environ.copy()
env['JAVA_TOOL_OPTIONS'] = ('-Xss256k -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -XX:ReservedCodeCacheSize=32m '
                            '-XX:MaxMetaspaceSize=256m -XX:CompressedClassSpaceSize=64m '
                            '-XX:MaxDirectMemorySize=32m -XX:MinHeapFreeRatio=10 -XX:MaxHeapFreeRatio=20 '
                            '-Djdk.nio.maxCachedBufferSize=262144')
env['NODE_OPTIONS'] = '--max-old-space-size=128'
class MemoryStatus(ctypes.Structure):
    _fields_ = [('length', ctypes.c_ulong), ('load', ctypes.c_ulong),
                ('totalPhysical', ctypes.c_ulonglong), ('availablePhysical', ctypes.c_ulonglong),
                ('totalPageFile', ctypes.c_ulonglong), ('availablePageFile', ctypes.c_ulonglong),
                ('totalVirtual', ctypes.c_ulonglong), ('availableVirtual', ctypes.c_ulonglong),
                ('extendedVirtual', ctypes.c_ulonglong)]
memory = MemoryStatus()
memory.length = ctypes.sizeof(memory)
if not ctypes.windll.kernel32.GlobalMemoryStatusEx(ctypes.byref(memory)):
    raise OSError('Cannot establish memory headroom')
result = {'kind': args.kind, 'passed': False, 'phaseGatePassed': False,
          'buildEvidence': 'full-java21/result.json',
          'buildScope': '738 three-profile Java 21 tests passed; online verify generated the aggregate SBOM.',
          'startedAt': datetime.now(timezone.utc).isoformat(),
          'headroomMiB': {'physical': memory.availablePhysical // (1024 * 1024),
                          'commit': memory.availablePageFile // (1024 * 1024)},
          'javaToolOptions': env['JAVA_TOOL_OPTIONS'], 'nodeOptions': env['NODE_OPTIONS']}
running_java = subprocess.check_output(['powershell', '-NoProfile', '-Command',
    '(Get-Process -Name java -ErrorAction SilentlyContinue | Measure-Object).Count'], text=True).strip()
result['otherJavaProcessesAtStart'] = int(running_java)
result['minimumHeadroomMiB'] = 1800
if min(result['headroomMiB'].values()) < 1800 or result['otherJavaProcessesAtStart'] != 0:
    result['notStarted'] = 'Require 1800 MiB physical and commit headroom and no other Java processes before launch.'
    (output / 'attempt.json').write_text(json.dumps(result, indent=2) + '\n')
    print(json.dumps(result, indent=2))
    raise SystemExit(2)
def sha(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()
scripts = [Path(__file__).resolve(), *(root / 'scripts' / name for name in
           ('server_radio_rotation_smoke.py', 'offline_client_radio_rotation_smoke.cjs',
            'server_smoke.py', 'server_lifecycle_smoke.py', 'offline_client_workflow_smoke.cjs'))]
result['sourceHashes'] = {path.relative_to(root).as_posix(): sha(path) for path in scripts}
for path in scripts:
    target = output / 'sources' / (path.relative_to(root).as_posix() + '.txt')
    target.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(path, target)
dependencies = [server, plugin, java, node_modules / 'mineflayer/package.json',
                *sorted((previous / 'libraries').rglob('*.jar'))]
result['inputs'] = {str(path): {'sha256': sha(path), 'bytes': path.stat().st_size} for path in dependencies}
target = output / 'server'
target.mkdir()
shutil.copy2(previous / 'eula.txt', target / 'eula.txt')
command = [sys.executable, str(root / 'scripts/server_radio_rotation_smoke.py'), '--java', str(java),
           '--node', 'C:/Program Files/nodejs/node.exe', '--server-jar', str(server),
           '--libraries-from', str(previous), '--plugin-jar', str(plugin), '--node-modules', str(node_modules),
           '--directory', str(target), '--kind', args.kind, '--port', '25679' if args.kind == 'paper' else '25680',
           '--heap-mb', '384', '--jvm-arg=-XX:ActiveProcessorCount=2',
           '--timeout', '300', '--client-timeout', '240', '--with-observer']
result['command'] = command
(output / 'attempt.json').write_text(json.dumps(result, indent=2) + '\n')
with (output / 'harness.log').open('x', encoding='utf-8') as log:
    completed = subprocess.run(command, cwd=root, env=env, stdout=log, stderr=subprocess.STDOUT)
result['exitCode'] = completed.returncode
result['endedAt'] = datetime.now(timezone.utc).isoformat()
result['sourceUnchanged'] = all(sha(root / name) == value for name, value in result['sourceHashes'].items())
result['inputsUnchanged'] = all(sha(Path(name)) == value['sha256'] for name, value in result['inputs'].items())
report = target / 'radio-rotation-evidence/result.json'
result['runtimePassed'] = json.loads(report.read_text()).get('passed') is True if report.is_file() else False
result['passed'] = completed.returncode == 0 and result['runtimePassed'] and result['sourceUnchanged'] and result['inputsUnchanged']
(output / 'attempt.json').write_text(json.dumps(result, indent=2) + '\n')
print(json.dumps({key: value for key, value in result.items() if key not in ('inputs', 'sourceHashes')}, indent=2))
raise SystemExit(0 if result['passed'] else 1)
