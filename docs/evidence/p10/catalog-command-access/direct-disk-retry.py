from collections import Counter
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
import time
import threading
import xml.etree.ElementTree as ET

root = Path(__file__).resolve().parents[2]
work = Path(__file__).resolve().parent
sys.path.insert(0, str(root / 'scripts'))
import build_release_candidate as builder

def read(path): return json.loads(path.read_text(encoding='utf-8-sig'))
def sha(path): return hashlib.sha256(path.read_bytes()).hexdigest()
def save(path, value): path.write_text(json.dumps(value, indent=2) + '\n')

parser = argparse.ArgumentParser()
parser.add_argument('--label', required=True)
parser.add_argument('--jdk', choices=('21', '25'), required=True)
parser.add_argument('--test', required=True)
parser.add_argument('--stack-kib', choices=('256', '512'), default='512')
args = parser.parse_args()
out = work / args.label
assert not out.exists(), out
provenance_file = f'runtime-{args.jdk}.json'
profiles = tuple(builder.PROFILES)
provenance = read(work / provenance_file)
source = Path(provenance['source'])
inputs = provenance['sourceInputs']
assert builder.build_input_hashes(root, profiles) == inputs
builder.verify_build_inputs(source, profiles, inputs)
for name, digest in provenance['compiledOutputs'].items(): assert sha(source / name) == digest, name
for name, digest in provenance['dependencySha256'].items(): assert sha(Path(name)) == digest, name
names = args.test.split(',')
assert len(names) == len(set(names)) and names
inventory = read(work / 'inventory.json')['testSourceInventory']
assert set(names) <= set(inventory)

class Memory(ctypes.Structure):
    _fields_ = [('length',ctypes.c_ulong),('load',ctypes.c_ulong),*[(name,ctypes.c_ulonglong) for name in ('totalPhysical','availablePhysical','totalPageFile','availablePageFile','totalVirtual','availableVirtual','extendedVirtual')]]

deadline = time.monotonic() + 180
while True:
    memory = Memory(); memory.length = ctypes.sizeof(memory)
    assert ctypes.windll.kernel32.GlobalMemoryStatusEx(ctypes.byref(memory))
    count = int(subprocess.check_output(['powershell', '-NoProfile', '-Command', '(Get-Process java,javaw -ErrorAction SilentlyContinue | Measure-Object).Count'], text=True).strip())
    admission = dict(physicalMiB=memory.availablePhysical//1048576, commitMiB=memory.availablePageFile//1048576,
                     otherJavaProcesses=count, minimumMiB=900, diskMiB=shutil.disk_usage(work).free//1048576, minimumDiskMiB=1024,
                     rationale='Direct JUnit only:160MiB heap,96MiB metaspace,24MiB code cache,serial GC; no Maven/compiler JVM. Headroom also covers bounded child lock probes. Disk admission raised to1024MiB after a previous593MiB start dropped below128MiB during gameplay.')
    with (work / 'direct-admission.jsonl').open('a') as stream:
        stream.write(json.dumps(dict(at=datetime.now(timezone.utc).isoformat(),label=args.label,**admission))+'\n')
    if min(admission['physicalMiB'], admission['commitMiB']) >= 900 and not count and admission['diskMiB'] >= 1024: break
    if time.monotonic() >= deadline:
        print(json.dumps(dict(notStarted=True, label=args.label, admission=admission)), flush=True)
        raise SystemExit(2)
    time.sleep(5)

out.mkdir()
temporary = out / 'temporary'; temporary.mkdir()
reports = out / 'raw-reports'
jdk = root.parent / '.toolchains' / ('jdk-21.0.13.0.2+1' if args.jdk=='21' else 'jdk-25.0.5.0.2+1')
java = jdk / 'bin/java.exe'
java_opts = ['-Xms16m','-Xmx160m','-Xss'+args.stack_kib+'k','-XX:+UseSerialGC','-XX:TieredStopAtLevel=1',
             '-XX:ReservedCodeCacheSize=24m','-XX:MaxMetaspaceSize=96m','-XX:CompressedClassSpaceSize=32m',
             '-XX:ActiveProcessorCount=2','-Djdk.nio.maxCachedBufferSize=262144', '-ea', '-Dfile.encoding=UTF-8',
             '-Djava.io.tmpdir='+str(temporary)]
env = os.environ.copy()
for key in ('JAVA_TOOL_OPTIONS', '_JAVA_OPTIONS', 'JDK_JAVA_OPTIONS', 'MAVEN_OPTS', 'MAVEN_ARGS'): env.pop(key,None)
env['JAVA_HOME'] = str(jdk); env['TEMP'] = str(temporary); env['TMP'] = str(temporary)
classpath = ';'.join([provenance['consoleJar'], *provenance['classpath']])
command = [str(java), *java_opts, '-cp', classpath, 'org.junit.platform.console.ConsoleLauncher', 'execute',
           '--include-engine=junit-jupiter','--reports-dir='+str(reports),'--details=summary',
           '--disable-ansi-colors','--fail-if-no-tests','--config=junit.jupiter.execution.parallel.enabled=false',
           *['--select-class='+name for name in names]]
# Existing core suites use classpath resources and temporary directories; Paper suites keep their module cwd.
cwd = source / 'stargenesis-paper'
result = dict(passed=False,executionMode=f'JUnit Platform Console1.11.4; freshly compiled JDK{args.jdk} release21 classes',
              startedAt=datetime.now(timezone.utc).isoformat(),command=command,cwd=str(cwd),jdk=str(jdk),
              javaOpts=java_opts,admission=admission,compiledSource=str(source),
              compiledRuntimeSha256=sha(work/provenance_file),compiledRuntimeFile=provenance_file,sourceInputs=len(inputs))
save(out/'source-hashes.json',inputs); save(out/'result.json',result)
disk_observation = {'minimumFreeDiskMiB':shutil.disk_usage(work).free//1048576,'sampleIntervalSeconds':0.25}
stop_monitor=threading.Event()
def observe_disk():
    while not stop_monitor.wait(0.25):
        disk_observation['minimumFreeDiskMiB']=min(disk_observation['minimumFreeDiskMiB'],shutil.disk_usage(work).free//1048576)
monitor=threading.Thread(target=observe_disk,daemon=True);monitor.start()
try:
    with (out/'junit.log').open('x',encoding='utf-8') as log:
        if True:
            process = subprocess.Popen(command,cwd=cwd,env=env,stdout=log,stderr=subprocess.STDOUT)
            resource_guard = dict(minimumAvailableMiB=256, minimumDiskMiB=128, sampleIntervalSeconds=0.25, aborted=False,
                                  initialPid=process.pid, minimumPhysicalMiB=admission['physicalMiB'], minimumCommitMiB=admission['commitMiB'])
            started_wait = time.monotonic()
            while process.poll() is None:
                memory = Memory(); memory.length = ctypes.sizeof(memory)
                assert ctypes.windll.kernel32.GlobalMemoryStatusEx(ctypes.byref(memory))
                resource_guard['minimumPhysicalMiB'] = min(resource_guard['minimumPhysicalMiB'], memory.availablePhysical//1048576)
                resource_guard['minimumCommitMiB'] = min(resource_guard['minimumCommitMiB'], memory.availablePageFile//1048576)
                if min(memory.availablePhysical, memory.availablePageFile)//1048576 < 256 or shutil.disk_usage(work).free//1048576 < 128 or time.monotonic()-started_wait > 1200:
                    resource_guard['aborted'] = True
                    resource_guard['reason'] = 'Memory below256MiB,disk below128MiB,or1200second bound reached'
                    # PID belongs to the subprocess just started above; only its own test/child tree is stopped.
                    killed = subprocess.run(['taskkill','/PID',str(process.pid),'/T','/F'],stdout=log,stderr=subprocess.STDOUT)
                    resource_guard['stopExitCode'] = killed.returncode
                    process.wait(timeout=30)
                    break
                time.sleep(0.25)
            completed = subprocess.CompletedProcess(command, process.returncode)
            result['resourceGuard'] = resource_guard
        else:
            completed = subprocess.run(command,cwd=cwd,env=env,stdout=log,stderr=subprocess.STDOUT)
finally:
    stop_monitor.set();monitor.join()
result['diskObservation']=disk_observation
result.update(exitCode=completed.returncode,endedAt=datetime.now(timezone.utc).isoformat())
save(out/'result.json',result)
raw = sorted(reports.glob('TEST-*.xml'))
if not raw:
    result.update(rawReports=0,reports=0,incomplete=True)
    save(out/'result.json',result)
    print(json.dumps(dict(label=args.label,passed=False,incomplete=True,resourceGuard=result['resourceGuard'])),flush=True)
    raise SystemExit(1)
assert len(raw)==1, raw
suite = ET.parse(raw[0]).getroot()
totals = {key:int(suite.get(key,'0')) for key in ('tests','failures','errors','skipped')}
case_groups = {}
for case in suite.findall('testcase'):
    name = case.get('classname'); assert name in names, name
    # Surefire omits () for plain zero-argument @Test methods; preserve all parameterized identities.
    if case.get('name').endswith('()'): case.set('name',case.get('name')[:-2])
    case_groups.setdefault(name,[]).append(case)
normalized = out/'reports'; normalized.mkdir()
for name, cases in case_groups.items():
    document = ET.Element('testsuite',name=name,tests=str(len(cases)),
                          failures=str(sum(c.find('failure') is not None for c in cases)),
                          errors=str(sum(c.find('error') is not None for c in cases)),
                          skipped=str(sum(c.find('skipped') is not None for c in cases)),
                          time=str(sum(float(c.get('time','0')) for c in cases)))
    document.extend(cases)
    ET.ElementTree(document).write(normalized/('TEST-'+name+'.xml'),encoding='utf-8',xml_declaration=True)
assert set(case_groups)==set(names), set(case_groups)^set(names)
assert sum(len(cases) for cases in case_groups.values())==totals['tests']
result.update(tests=totals,reports=len(case_groups),rawReports=len(raw),sourceUnchanged=builder.build_input_hashes(root, profiles)==inputs,
              compiledOutputsUnchanged=all(sha(source/name)==digest for name,digest in provenance['compiledOutputs'].items()),
              dependenciesUnchanged=all(sha(Path(name))==digest for name,digest in provenance['dependencySha256'].items()))
builder.verify_build_inputs(source, profiles, inputs)
result['passed'] = completed.returncode==0 and not result['resourceGuard']['aborted'] and totals['tests']>0 and not any(totals[k] for k in ('failures','errors','skipped')) and all(result[k] for k in ('sourceUnchanged','compiledOutputsUnchanged','dependenciesUnchanged'))
save(out/'result.json',result)
print(json.dumps(dict(label=args.label,passed=result['passed'],tests=totals,reports=len(case_groups),exitCode=completed.returncode)),flush=True)
raise SystemExit(0 if result['passed'] else 1)
