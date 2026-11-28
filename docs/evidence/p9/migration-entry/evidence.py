from collections import Counter
from datetime import datetime, timezone
from pathlib import Path
import hashlib, json, os, shutil, subprocess, sys, zipfile
import xml.etree.ElementTree as ET
root=Path.cwd();work=root/'.work/settlement-migration-entry';out=root/'docs/evidence/p9/migration-entry'
sys.path.insert(0,str(root/'scripts'))
import build_release_candidate as builder
labels=('focused-21','focused-25')
def read(p):return json.loads(p.read_text(encoding='utf-8-sig'))
def sha(data):return hashlib.sha256(data).hexdigest()
def write(p,v):p.write_text(json.dumps(v,indent=2,ensure_ascii=False)+'\n',encoding='utf-8')
def norm(p):return os.path.normcase(os.path.normpath(p))
def cases_from_zip(path,expected_count,expected_reports):
    cases=Counter();jars=set();versions=set();totals=dict(tests=0,failures=0,errors=0,skipped=0)
    with zipfile.ZipFile(path) as z:
        assert len(z.namelist())==expected_reports
        for name in z.namelist():
            suite=ET.fromstring(z.read(name))
            for key in totals:totals[key]+=int(suite.get(key,'0'))
            for case in suite.findall('testcase'):cases[(case.get('classname'),case.get('name'))]+=1
            props={p.get('name'):p.get('value') for p in suite.find('properties')}
            jars.update(p for p in props['surefire.test.class.path'].split(';') if p.endswith('.jar'))
            versions.add(props['java.specification.version'])
    assert totals==dict(tests=expected_count,failures=0,errors=0,skipped=0)
    assert sum(cases.values())==expected_count
    return cases,jars,versions
baseline_path=root/'docs/evidence/p9/execution-entry/final-21/reports.zip'
baseline,_,_=cases_from_zip(baseline_path,360,27)
if '--verify' not in sys.argv:
    base=read(work/'base.json')['baseCommit']
    assert subprocess.check_output(['git','rev-parse','HEAD'],text=True).strip()==base
    inputs=read(work/'focused-21/source-hashes.json')
    assert len(inputs)==348 and inputs==read(work/'focused-25/source-hashes.json')==builder.build_input_hashes(root)
    out.mkdir(parents=True,exist_ok=False);(out/'.gitattributes').write_text('* -text -whitespace\n')
    known=read(root/'docs/evidence/p9/execution-entry/dependencies.json')['final-21'];known={norm(p):v for p,v in known.items()}
    dependencies={};observations={}
    for label in labels:
        source=work/label;target=out/label;target.mkdir()
        result=read(source/'result.json');builder.verify_build_inputs(source/'source',(),inputs)
        assert result['passed'] and result['sourceUnchanged'] and result['reports']==29 and result['exitCode']==0
        for name in ('result.json','source-hashes.json','maven.log'):shutil.copy2(source/name,target/name)
        with zipfile.ZipFile(target/'reports.zip','x',compression=zipfile.ZIP_DEFLATED,compresslevel=6) as z:
            for p in sorted((source/'reports').rglob('TEST-*.xml')):z.write(p,p.relative_to(source/'reports').as_posix())
        seen,jars,versions=cases_from_zip(target/'reports.zip',399,29);observations[label]=seen
        assert versions=={label[-2:]} and not baseline-seen
        dependencies[label]={}
        for name in sorted(jars):
            value=sha(Path(name).read_bytes());assert value==known[norm(name)],name
            dependencies[label][name]=value
        assert len(dependencies[label])==64
    assert observations['focused-21']==observations['focused-25']
    with zipfile.ZipFile(out/'source.zip','x',compression=zipfile.ZIP_DEFLATED,compresslevel=6) as z:
        for name,value in sorted(inputs.items()):
            data=(work/'focused-21/source'/name).read_bytes();assert sha(data)==value
            z.writestr(name,data)
    write(out/'source-hashes.json',inputs);write(out/'dependencies.json',dependencies)
    previous=read(root/'docs/evidence/p9/execution-entry/source-hashes.json')
    changed={name:value for name,value in inputs.items() if previous.get(name)!=value};assert not previous.keys()-inputs.keys()
    checks=[]
    for cmd in ([sys.executable,'scripts/check_boundaries.py'],['git','diff','--check']):
        result=subprocess.run(cmd,capture_output=True,text=True,encoding='utf-8',errors='replace')
        checks.append(dict(command=cmd,exitCode=result.returncode,stdout=result.stdout,stderr=result.stderr));assert result.returncode==0
    write(out/'checks.json',checks)
    for name in ('validate.py','run_when_available.py','evidence.py'):shutil.copy2(work/name,out/name)
    write(out/'summary.json',dict(recordedAt=datetime.now(timezone.utc).isoformat(),baseCommit=base,
        testsPerJdk=399,suitesPerJdk=29,newTests=39,previousCasesPreserved=360,sourceInputs=348,changedInputs=changed,
        archivedOriginalReports=58,newTestCases=sorted(observations['focused-21']-baseline),
        baselineReports=dict(path=baseline_path.relative_to(root).as_posix(),sha256=sha(baseline_path.read_bytes())),
        dependencyJarsCheckedAfterRuns=64,
        validationMode='JDK21/25 each independently compiled five default modules from identical348 inputs and passed399 related cases/29 suites. All360 prior cases retained;39 new migration entry cases. No failed or skipped cases in either run.',
        resourceMode='Serial192MiB heap/128MiB metaspace;1000MiB physical+commit,256MiB disk,no otherJava admission. Both runs terminal;no cleanup,compression or deletion.',
        scope='Default-off migration entry with explicit independent player permission,named trusted policy and audit clock. Exact source hash/revision,full history and binding;no asset API used. Real temp files and strict thread/policy proxies only. No real trust policy,enabling,actual migration,server,candidate,acceptance or push.',
        inventoryExpectation=dict(defaultTests=1114,defaultSuites=117,allProfileTests=1172,allProfileSuites=121,fullCurrentRun=False)))
    write(out/'manifest.json',{p.relative_to(out).as_posix():dict(bytes=p.stat().st_size,sha256=sha(p.read_bytes())) for p in out.rglob('*') if p.is_file()})
manifest=read(out/'manifest.json')
assert set(manifest)=={p.relative_to(out).as_posix() for p in out.rglob('*') if p.is_file() and p.name!='manifest.json'}
for name,value in manifest.items():
    data=(out/name).read_bytes();assert len(data)==value['bytes'] and sha(data)==value['sha256'],name
inputs=read(out/'source-hashes.json');assert inputs==builder.build_input_hashes(root) and len(inputs)==348
with zipfile.ZipFile(out/'source.zip') as z:
    assert {name:sha(z.read(name)) for name in z.namelist()}==inputs
    if '--staged' in sys.argv:
        for name in inputs:
            staged=subprocess.check_output(['git','show',':'+name])
            assert staged.replace(b'\r\n',b'\n')==z.read(name).replace(b'\r\n',b'\n'),name
summary=read(out/'summary.json');seen={}
assert sha(baseline_path.read_bytes())==summary['baselineReports']['sha256']
for label in labels:
    seen[label],_,versions=cases_from_zip(out/label/'reports.zip',399,29)
    assert versions=={label[-2:]} and not baseline-seen[label]
assert seen['focused-21']==seen['focused-25']
assert [list(case) for case in sorted(seen['focused-21']-baseline)]==summary['newTestCases'] and len(summary['newTestCases'])==39
for label,values in read(out/'dependencies.json').items():
    for name,value in values.items():assert sha(Path(name).read_bytes())==value,name
assert all(check['exitCode']==0 for check in read(out/'checks.json'))
print(json.dumps(dict(passed=True,files=len(manifest),sourceInputs=348,testsPerJdk=399,newTests=39,archivedOriginalReports=58)))
