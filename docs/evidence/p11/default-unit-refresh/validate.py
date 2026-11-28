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
import threading
import xml.etree.ElementTree as ET

root = Path(__file__).resolve().parents[2]
work = Path(__file__).resolve().parent
sys.path.insert(0, str(root / 'scripts'))
import build_release_candidate as builder
parser = argparse.ArgumentParser()
parser.add_argument('--label', required=True)
parser.add_argument('--jdk', choices=('21','25'), default='21')
parser.add_argument('--test', default='*Settlement*Test')
parser.add_argument('--full', action='store_true')
parser.add_argument('--minimum-headroom', type=int)
args = parser.parse_args()
out = work / args.label
assert not out.exists()
class Memory(ctypes.Structure):
    _fields_ = [('length',ctypes.c_ulong),('load',ctypes.c_ulong),*[(name,ctypes.c_ulonglong) for name in ('totalPhysical','availablePhysical','totalPageFile','availablePageFile','totalVirtual','availableVirtual','extendedVirtual')]]
m=Memory(); m.length=ctypes.sizeof(m)
assert ctypes.windll.kernel32.GlobalMemoryStatusEx(ctypes.byref(m))
count=int(subprocess.check_output(['powershell','-NoProfile','-Command','(Get-Process java,javaw -ErrorAction SilentlyContinue | Measure-Object).Count'],text=True).strip())
admission={'physicalMiB':m.availablePhysical//1048576,'commitMiB':m.availablePageFile//1048576,'otherJavaProcesses':count,'minimumMiB':900 if args.full else 750}
if args.minimum_headroom is not None:
    admission['minimumMiB']=max(admission['minimumMiB'],args.minimum_headroom)
admission.update(diskMiB=shutil.disk_usage(work).free//1048576, minimumDiskMiB=512 if args.full else 256)
with (work/'admission.jsonl').open('a',encoding='utf-8') as stream:
    stream.write(json.dumps({'at':datetime.now(timezone.utc).isoformat(),'label':args.label,**admission})+'\n')
if min(admission['physicalMiB'],admission['commitMiB'])<admission['minimumMiB'] or count or admission['diskMiB']<admission['minimumDiskMiB']:
    print(json.dumps({'notStarted':admission}),flush=True)
    raise SystemExit(2)
out.mkdir()
source=out/'source'
input_root = root
builder.copy_build_inputs(input_root, source)
hashes={path.relative_to(source).as_posix():builder.sha256(path) for path in source.rglob('*') if path.is_file()}
(out/'source-hashes.json').write_text(json.dumps(hashes,indent=2)+'\n')
jdk=root.parent/'.toolchains'/('jdk-21.0.13.0.2+1' if args.jdk=='21' else 'jdk-25.0.5.0.2+1')
env=os.environ.copy()
temporary=out/'temporary'
temporary.mkdir()
env['TEMP']=str(temporary);env['TMP']=str(temporary)
env['JAVA_HOME']=str(jdk);env['PATH']=str(jdk/'bin')+os.pathsep+env.get('PATH','')
env['MAVEN_OPTS']='-Xms16m -Xmx192m -Xss256k -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -XX:ReservedCodeCacheSize=32m -XX:MaxMetaspaceSize=128m -XX:CompressedClassSpaceSize=32m -XX:ActiveProcessorCount=2 -Djdk.nio.maxCachedBufferSize=262144'
if args.full:
    env['MAVEN_OPTS']=env['MAVEN_OPTS'].replace('-Xmx192m','-Xmx256m').replace('-XX:MaxMetaspaceSize=128m','-XX:MaxMetaspaceSize=160m')
env['JAVA_TOOL_OPTIONS']='-Xms8m -Xmx64m -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -XX:ReservedCodeCacheSize=16m -XX:MaxMetaspaceSize=64m -XX:CompressedClassSpaceSize=16m -XX:ActiveProcessorCount=2'
env.pop('MAVEN_ARGS',None)
cmd=[str(source/'mvnw.cmd'),'-B','-ntp','-o','-DforkCount=0']
if not args.full:cmd+=['-Dtest='+args.test,'-Dsurefire.failIfNoSpecifiedTests=false','-pl','stargenesis-paper','-am']
cmd+=['test']
result={'passed':False,'admission':admission,'startedAt':datetime.now(timezone.utc).isoformat(),'command':cmd,'jdk':str(jdk),'mavenOpts':env['MAVEN_OPTS'],'javaToolOptions':env['JAVA_TOOL_OPTIONS'],'temporaryDirectory':str(temporary)}
(out/'result.json').write_text(json.dumps(result,indent=2)+'\n')
disk_observation = {'minimumFreeDiskMiB':shutil.disk_usage(work).free//1048576,'sampleIntervalSeconds':0.25}
stop_monitor=threading.Event()
def observe_disk():
    while not stop_monitor.wait(0.25):
        disk_observation['minimumFreeDiskMiB']=min(disk_observation['minimumFreeDiskMiB'],shutil.disk_usage(work).free//1048576)
monitor=threading.Thread(target=observe_disk,daemon=True);monitor.start()
try:
    with (out/'maven.log').open('x',encoding='utf-8') as log:
        completed=subprocess.run(cmd,cwd=source,env=env,stdout=log,stderr=subprocess.STDOUT)
finally:
    stop_monitor.set();monitor.join()
result['diskObservation']=disk_observation
reports=list(source.glob('stargenesis-*/target/surefire-reports/TEST-*.xml'))
totals={key:sum(int(ET.parse(path).getroot().get(key,'0')) for path in reports) for key in ('tests','failures','errors','skipped')}
for path in reports:
    dest=out/'reports'/path.relative_to(source);dest.parent.mkdir(parents=True,exist_ok=True);shutil.copy2(path,dest)
result.update(exitCode=completed.returncode,endedAt=datetime.now(timezone.utc).isoformat(),tests=totals,reports=len(reports),sourceUnchanged=builder.build_input_hashes(source)==hashes)
result['passed']=completed.returncode==0 and totals['tests']>0 and not any(totals[k] for k in ('failures','errors','skipped')) and result['sourceUnchanged']
(out/'result.json').write_text(json.dumps(result,indent=2)+'\n')
print(json.dumps(result,indent=2),flush=True)
raise SystemExit(0 if result['passed'] else 1)
