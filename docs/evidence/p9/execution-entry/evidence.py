from collections import Counter
from datetime import datetime, timezone
from pathlib import Path
import hashlib, json, os, shutil, subprocess, sys, zipfile
import xml.etree.ElementTree as ET

root=Path.cwd(); work=root/'.work/settlement-execution'; out=root/'docs/evidence/p9/execution-entry'
sys.path.insert(0,str(root/'scripts'))
import build_release_candidate as builder
labels=('focused-21','revised-21','final-21','final-25')
expected={'focused-21':(355,3),'revised-21':(360,2),'final-21':(360,0),'final-25':(360,0)}
def read(p): return json.loads(p.read_text(encoding='utf-8-sig'))
def sha(data): return hashlib.sha256(data).hexdigest()
def write(p,v): p.write_text(json.dumps(v,indent=2,ensure_ascii=False)+'\n',encoding='utf-8')
def norm(p): return os.path.normcase(os.path.normpath(p))
def reports(path, count, failures):
    cases=Counter(); failed=[]; jars=set(); versions=set(); totals=dict(tests=0,failures=0,errors=0,skipped=0)
    with zipfile.ZipFile(path) as z:
        assert len(z.namelist())==27
        for name in z.namelist():
            suite=ET.fromstring(z.read(name))
            for key in totals: totals[key]+=int(suite.get(key,'0'))
            for case in suite.findall('testcase'):
                item=(case.get('classname'),case.get('name'));cases[item]+=1
                if case.find('failure') is not None or case.find('error') is not None:failed.append(item)
            props={p.get('name'):p.get('value') for p in suite.find('properties')}
            jars.update(p for p in props['surefire.test.class.path'].split(';') if p.endswith('.jar'))
            versions.add(props['java.specification.version'])
    assert totals==dict(tests=count,failures=failures,errors=0,skipped=0)
    assert sum(cases.values())==count
    return cases,sorted(failed),jars,versions

def archive_inputs(target,source,hashes):
    builder.verify_build_inputs(source,(),hashes)
    with zipfile.ZipFile(target,'x',compression=zipfile.ZIP_DEFLATED,compresslevel=6) as z:
        for name,value in sorted(hashes.items()):
            data=(source/name).read_bytes();assert sha(data)==value
            z.writestr(name,data)

baseline_path=root/'docs/evidence/p9/migration-diagnostics/final-21/reports.zip'
baseline=Counter()
with zipfile.ZipFile(baseline_path) as z:
    for name in z.namelist():
        for case in ET.fromstring(z.read(name)).findall('testcase'):
            baseline[(case.get('classname'),case.get('name'))]+=1
assert sum(baseline.values())==311

if '--verify' not in sys.argv:
    base=read(work/'base.json')['baseCommit']
    assert subprocess.check_output(['git','rev-parse','HEAD'],text=True).strip()==base
    inputs=read(work/'final-21/source-hashes.json')
    assert len(inputs)==342 and inputs==read(work/'final-25/source-hashes.json')==builder.build_input_hashes(root)
    out.mkdir(parents=True,exist_ok=False)
    (out/'.gitattributes').write_text('* -text -whitespace\n')
    known=read(root/'docs/evidence/p9/migration-diagnostics/dependencies.json')['final-21']
    known={norm(p):value for p,value in known.items()}
    dependencies={}; observations={}; recorded_failures={}
    for label in labels:
        source=work/label; target=out/label; target.mkdir()
        result=read(source/'result.json'); hashes=read(source/'source-hashes.json')
        builder.verify_build_inputs(source/'source',(),hashes)
        assert result['sourceUnchanged'] and result['reports']==27
        assert result['passed']==label.startswith('final-')
        assert result['exitCode']==(0 if label.startswith('final-') else 1)
        for name in ('result.json','source-hashes.json','maven.log'):shutil.copy2(source/name,target/name)
        with zipfile.ZipFile(target/'reports.zip','x',compression=zipfile.ZIP_DEFLATED,compresslevel=6) as z:
            for file in sorted((source/'reports').rglob('TEST-*.xml')):z.write(file,file.relative_to(source/'reports').as_posix())
        seen,failures,jars,versions=reports(target/'reports.zip',*expected[label]);observations[label]=seen;recorded_failures[label]=failures
        assert versions=={label[-2:]} and not baseline-seen
        dependencies[label]={}
        for path in sorted(jars):
            actual=sha(Path(path).read_bytes());assert known[norm(path)]==actual,path
            dependencies[label][path]=actual
        assert len(dependencies[label])==64
    assert observations['final-21']==observations['final-25']==observations['revised-21']
    assert not observations['focused-21']-observations['final-21']
    archive_inputs(out/'source.zip',work/'final-21/source',inputs)
    archive_inputs(out/'initial-source.zip',work/'focused-21/source',read(work/'focused-21/source-hashes.json'))
    archive_inputs(out/'revised-source.zip',work/'revised-21/source',read(work/'revised-21/source-hashes.json'))
    write(out/'source-hashes.json',inputs);write(out/'dependencies.json',dependencies)
    previous=read(root/'docs/evidence/p9/migration-diagnostics/source-hashes.json')
    changed={name:value for name,value in inputs.items() if previous.get(name)!=value}
    assert not previous.keys()-inputs.keys()
    checks=[]
    for cmd in ([sys.executable,'scripts/check_boundaries.py'],['git','diff','--check']):
        result=subprocess.run(cmd,capture_output=True,text=True,encoding='utf-8',errors='replace')
        checks.append(dict(command=cmd,exitCode=result.returncode,stdout=result.stdout,stderr=result.stderr));assert result.returncode==0
    write(out/'checks.json',checks)
    for name in ('validate.py','run_when_available.py','evidence.py'):shutil.copy2(work/name,out/name)
    audit=out/'provider-audit';audit.mkdir()
    owner=Path(r'C:\Users\Administrator\Documents\StarChronicle-audit\starcore-all-stages')
    pinned='9d8617fa5d57fa832a4ad18eb9dd50f643dc5951'
    audit_files={}
    for name in ('src/main/java/dev/starcore/starcore/foundation/economy/EconomyService.java',
                 'src/main/java/dev/starcore/starcore/module/resource/TradeSettlementCoordinator.java'):
        data=subprocess.check_output(['git','show',pinned+':'+name],cwd=owner)
        target=audit/Path(name).name;target.write_bytes(data);audit_files[name]=dict(sha256=sha(data),bytes=len(data))
    write(audit/'summary.json',dict(sourceCommit=pinned,files=audit_files,scope='Read-only git show of pinned source;other checkout not modified. EconomyService player transfer has no external idempotency key;TradeSettlementCoordinator explicitly has no asset effects. This is an API inspection,not proof that every possible upstream implementation lacks such a service.'))
    write(out/'summary.json',dict(recordedAt=datetime.now(timezone.utc).isoformat(),baseCommit=base,
        testsPerJdk=360,suitesPerJdk=27,newTests=49,previousCasesPreserved=311,sourceInputs=342,
        changedInputs=changed,archivedOriginalReports=108,newTestCases=sorted(observations['final-21']-baseline),
        failedRuns=recorded_failures,
        baselineReports=dict(path=baseline_path.relative_to(root).as_posix(),sha256=sha(baseline_path.read_bytes())),
        dependencyJarsCheckedAfterRuns=64,
        validationMode='Each finalJDK independently compiled five default modules from identical342 inputs and passed360 related cases. Initial355 run had3 wrong exception-wrapper assertions. Revised360 run had2 incorrectly edited assertion sites;final correction is test-only. Production additionally checks expiry after final provider callback,covered by new fault test. All failures/source snapshots retained.',
        resourceMode='Serial192MiB heap/128MiB metaspace;1000MiB physical+commit,256MiB disk,no otherJava admission. All four runs terminal;no cleanup/compression or deletions.',
        scope='Default-off execution host,explicit player permission and named external transaction policy/provider. Real temp files and strict region/provider proxies. No real provider or policy registration,enabling,runtime server,candidate,acceptance or push.',
        inventoryExpectation=dict(defaultTests=1075,defaultSuites=115,allProfileTests=1133,allProfileSuites=119,fullCurrentRun=False)))
    write(out/'manifest.json',{p.relative_to(out).as_posix():dict(bytes=p.stat().st_size,sha256=sha(p.read_bytes())) for p in out.rglob('*') if p.is_file()})

manifest=read(out/'manifest.json')
assert set(manifest)=={p.relative_to(out).as_posix() for p in out.rglob('*') if p.is_file() and p.name!='manifest.json'}
for name,value in manifest.items():
    data=(out/name).read_bytes();assert len(data)==value['bytes'] and sha(data)==value['sha256'],name
inputs=read(out/'source-hashes.json');assert inputs==builder.build_input_hashes(root) and len(inputs)==342
with zipfile.ZipFile(out/'source.zip') as z:
    assert {name:sha(z.read(name)) for name in z.namelist()}==inputs
    if '--staged' in sys.argv:
        for name in inputs:
            staged=subprocess.check_output(['git','show',':'+name])
            assert staged.replace(b'\r\n',b'\n')==z.read(name).replace(b'\r\n',b'\n'),name
for archive,label in (('initial-source.zip','focused-21'),('revised-source.zip','revised-21')):
    with zipfile.ZipFile(out/archive) as z:
        assert {name:sha(z.read(name)) for name in z.namelist()}==read(out/label/'source-hashes.json')
summary=read(out/'summary.json'); seen={}
assert sha(baseline_path.read_bytes())==summary['baselineReports']['sha256']
for label in labels:
    seen[label],failed,jars,versions=reports(out/label/'reports.zip',*expected[label])
    assert versions=={label[-2:]} and not baseline-seen[label]
    assert [list(case) for case in failed]==summary['failedRuns'][label]
assert seen['final-21']==seen['final-25']==seen['revised-21']
assert [list(case) for case in sorted(seen['final-21']-baseline)]==summary['newTestCases']
assert len(summary['newTestCases'])==49 and not seen['focused-21']-seen['final-21']
for label,dependencies in read(out/'dependencies.json').items():
    for name,value in dependencies.items():assert sha(Path(name).read_bytes())==value,name
assert all(check['exitCode']==0 for check in read(out/'checks.json'))
print(json.dumps(dict(passed=True,files=len(manifest),sourceInputs=342,testsPerJdk=360,newTests=49,archivedOriginalReports=108)))
