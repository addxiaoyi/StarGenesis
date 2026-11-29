from datetime import datetime, timezone
from pathlib import Path
import argparse
import ctypes
from ctypes import wintypes
import hashlib
import json
import os
import shutil
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

root = Path(__file__).resolve().parents[2]
work = Path(__file__).resolve().parent
sys.path[:0] = [str(work), str(root / 'scripts')]
import build_release_candidate as builder
import dependencies

parser = argparse.ArgumentParser()
parser.add_argument('--label', required=True)
parser.add_argument('--jdk', choices=('21','25'), required=True)
parser.add_argument('--test', required=True)
parser.add_argument('--expected-inputs',type=int,required=True)
args = parser.parse_args()
out = work / args.label
assert not out.exists()
profiles = tuple(builder.PROFILES)

def save(path, value): path.write_text(json.dumps(value,indent=2)+'\n',encoding='utf-8')
def sha(path): return hashlib.sha256(path.read_bytes()).hexdigest()

class Memory(ctypes.Structure):
    _fields_ = [('length',ctypes.c_ulong),('load',ctypes.c_ulong),*[(name,ctypes.c_ulonglong) for name in ('totalPhysical','availablePhysical','totalPageFile','availablePageFile','totalVirtual','availableVirtual','extendedVirtual')]]

def memory():
    result = Memory(); result.length = ctypes.sizeof(result)
    assert ctypes.windll.kernel32.GlobalMemoryStatusEx(ctypes.byref(result))
    return result.availablePhysical//1048576,result.availablePageFile//1048576

class ProcessEntry(ctypes.Structure):
    _fields_=[('dwSize',wintypes.DWORD),('cntUsage',wintypes.DWORD),('th32ProcessID',wintypes.DWORD),
              ('th32DefaultHeapID',ctypes.c_size_t),('th32ModuleID',wintypes.DWORD),('cntThreads',wintypes.DWORD),
              ('th32ParentProcessID',wintypes.DWORD),('pcPriClassBase',wintypes.LONG),('dwFlags',wintypes.DWORD),
              ('szExeFile',wintypes.WCHAR*260)]

def java_count():
    kernel=ctypes.WinDLL('kernel32',use_last_error=True)
    kernel.CreateToolhelp32Snapshot.argtypes=[wintypes.DWORD,wintypes.DWORD]
    kernel.CreateToolhelp32Snapshot.restype=wintypes.HANDLE
    for name in ('Process32FirstW','Process32NextW'):
        method=getattr(kernel,name);method.argtypes=[wintypes.HANDLE,ctypes.POINTER(ProcessEntry)];method.restype=wintypes.BOOL
    kernel.CloseHandle.argtypes=[wintypes.HANDLE];kernel.CloseHandle.restype=wintypes.BOOL
    handle=kernel.CreateToolhelp32Snapshot(2,0)
    if handle==ctypes.c_void_p(-1).value:raise ctypes.WinError(ctypes.get_last_error())
    count=0
    try:
        entry=ProcessEntry();entry.dwSize=ctypes.sizeof(entry)
        if not kernel.Process32FirstW(handle,ctypes.byref(entry)):raise ctypes.WinError(ctypes.get_last_error())
        while True:
            if entry.szExeFile.lower() in ('java.exe','javaw.exe'):count+=1
            if not kernel.Process32NextW(handle,ctypes.byref(entry)):
                error=ctypes.get_last_error()
                if error!=18:raise ctypes.WinError(error)
                break
    finally:kernel.CloseHandle(handle)
    return count

deadline = time.monotonic() + 300
while True:
    physical,commit = memory()
    try:count=java_count();probe_error=None
    except OSError as failure:count=-1;probe_error=str(failure)
    admission = dict(physicalMiB=physical,commitMiB=commit,otherJavaProcesses=count,minimumMiB=1000,
                     diskMiB=shutil.disk_usage(work).free//1048576,minimumDiskMiB=1024,
                     processProbe='Win32 Toolhelp32Snapshot',processProbeError=probe_error)
    with (work/'admission.jsonl').open('a',encoding='utf-8') as stream:
        stream.write(json.dumps(dict(at=datetime.now(timezone.utc).isoformat(),label=args.label,**admission))+'\n')
    if min(physical,commit)>=1000 and not count and admission['diskMiB']>=1024: break
    if time.monotonic()>=deadline:
        print(json.dumps(dict(notStarted=True,label=args.label,admission=admission)),flush=True); raise SystemExit(2)
    time.sleep(5)

dependency_snapshot=dependencies.capture()
out.mkdir();save(out/'provider-dependencies.json',dependency_snapshot)
source=out/'source';builder.copy_build_inputs(root,source,profiles)
inputs={p.relative_to(source).as_posix():sha(p) for p in source.rglob('*') if p.is_file()}
assert len(inputs)==args.expected_inputs
builder.verify_build_inputs(source,profiles,inputs)
save(out/'source-hashes.json',inputs)
jdk=root.parent/'.toolchains'/('jdk-21.0.13.0.2+1' if args.jdk=='21' else 'jdk-25.0.5.0.2+1')
temporary=out/'temporary';temporary.mkdir()
env=os.environ.copy()
for key in ('JAVA_TOOL_OPTIONS','_JAVA_OPTIONS','JDK_JAVA_OPTIONS','MAVEN_OPTS','MAVEN_ARGS'):env.pop(key,None)
env.update(JAVA_HOME=str(jdk),PATH=str(jdk/'bin')+os.pathsep+env.get('PATH',''),TEMP=str(temporary),TMP=str(temporary))
env['MAVEN_OPTS']='-Xms16m -Xmx192m -Xss512k -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -XX:ReservedCodeCacheSize=32m -XX:MaxMetaspaceSize=128m -XX:CompressedClassSpaceSize=32m -XX:ActiveProcessorCount=2 -Djdk.nio.maxCachedBufferSize=262144'
env['JAVA_TOOL_OPTIONS']='-Xms8m -Xmx64m -Xss512k -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -XX:ReservedCodeCacheSize=16m -XX:MaxMetaspaceSize=64m -XX:CompressedClassSpaceSize=16m -XX:ActiveProcessorCount=2'
command=[str(source/'mvnw.cmd'),'-B','-ntp','-e','-o','-DforkCount=0','-P'+','.join(profiles),'-Dtest='+args.test,
         '-Dsurefire.failIfNoSpecifiedTests=false','-pl','stargenesis-helstera,stargenesis-craftengine,stargenesis-cookery','-am','test']
result=dict(passed=False,startedAt=datetime.now(timezone.utc).isoformat(),command=command,jdk=str(jdk),
    admission=admission,mavenOpts=env['MAVEN_OPTS'],javaToolOptions=env['JAVA_TOOL_OPTIONS'],temporaryDirectory=str(temporary))
save(out/'result.json',result)
guard=dict(sampleIntervalSeconds=0.25,minimumAvailableMiB=384,maximumSeconds=1200,aborted=False,
           minimumPhysicalMiB=admission['physicalMiB'],minimumCommitMiB=admission['commitMiB'],minimumFreeDiskMiB=admission['diskMiB'])
with (out/'maven.log').open('x',encoding='utf-8') as log:
    process=subprocess.Popen(command,cwd=source,env=env,stdout=log,stderr=subprocess.STDOUT)
    guard['pid']=process.pid; started=time.monotonic()
    while process.poll() is None:
        physical,commit=memory();disk=shutil.disk_usage(work).free//1048576
        for key,value in (('minimumPhysicalMiB',physical),('minimumCommitMiB',commit),('minimumFreeDiskMiB',disk)):
            guard[key]=min(guard[key],value)
        if min(physical,commit)<384 or disk<128 or time.monotonic()-started>1200:
            guard.update(aborted=True,reason='Available memory below384MiB,disk below128MiB,or1200second timeout')
            stopped=subprocess.run(['taskkill','/PID',str(process.pid),'/T','/F'],stdout=log,stderr=subprocess.STDOUT)
            guard['stopExitCode']=stopped.returncode;process.wait(timeout=30);break
        time.sleep(0.25)
result.update(exitCode=process.returncode,endedAt=datetime.now(timezone.utc).isoformat(),resourceGuard=guard)
save(out/'result.json',result)
reports=sorted(source.glob('stargenesis-*/target/surefire-reports/TEST-*.xml'))
totals={key:0 for key in ('tests','failures','errors','skipped')};test_dependencies={}
for path in reports:
    suite=ET.parse(path).getroot()
    for key in totals:totals[key]+=int(suite.get(key,'0'))
    destination=out/'reports'/path.relative_to(source);destination.parent.mkdir(parents=True,exist_ok=True);shutil.copy2(path,destination)
    props={p.get('name'):p.get('value') for p in suite.find('properties')}
    for name in props['surefire.test.class.path'].split(';'):
        if not name:continue
        entry=Path(name);assert entry.exists()
        if entry.is_file():test_dependencies[name]=sha(entry)
        else:assert entry.is_relative_to(source)
save(out/'test-dependencies.json',test_dependencies)
compiled={p.relative_to(source).as_posix():sha(p) for module in builder.selected_modules(profiles)
          for leaf in ('classes','test-classes') for p in (source/module/'target'/leaf).rglob('*') if p.is_file()}
save(out/'compiled-hashes.json',compiled)
result.update(tests=totals,reports=len(reports),sourceUnchanged=builder.build_input_hashes(source,profiles)==inputs==builder.build_input_hashes(root,profiles),
              dependenciesUnchanged=dependencies.capture()==dependency_snapshot,compiledFiles=len(compiled))
try:
    builder.verify_build_inputs(source,profiles,inputs);result['noJvmDiagnostics']=True
except RuntimeError as failure:
    result['noJvmDiagnostics']=False;result['inputVerificationError']=str(failure)
result['passed']=process.returncode==0 and totals['tests']>0 and not any(totals[k] for k in ('failures','errors','skipped')) and all(result[k] for k in ('sourceUnchanged','dependenciesUnchanged','noJvmDiagnostics')) and not guard['aborted']
save(out/'result.json',result)
print(json.dumps(dict(label=args.label,passed=result['passed'],tests=totals,reports=len(reports),exitCode=result['exitCode'])),flush=True)
raise SystemExit(0 if result['passed'] else 1)
