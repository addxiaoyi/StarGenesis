from collections import Counter
from datetime import datetime, timezone
from pathlib import Path
import fnmatch, hashlib, json, os, shutil, subprocess, sys, zipfile
import xml.etree.ElementTree as ET

root=Path.cwd();work=root/'.work/signed-arena-entry';out=root/'docs/evidence/p10/signed-arena-entry'
sys.path.insert(0,str(root/'scripts'))
import build_release_candidate as builder
labels=('final-21','final-25')
patterns=('*Blueprint*Test','*Design*Test','*Publisher*Test','*ArenaRuleset*Test','ArenaDraft*Test','ArenaDependencyClosureTest','SignedArena*Test','DocumentDirectoryLock*Test','PluginDescriptorTest','PersistentWorkerTest')
baseline_root=root/'docs/evidence/p11/default-unit-closure'
baseline_paths=[baseline_root/'focused-21/reports.zip',*[baseline_root/f'java21-{name}/reports.zip' for name in ('core','gameplay','communication','operations')]]

def read(p):return json.loads(p.read_text(encoding='utf-8-sig'))
def sha(data):return hashlib.sha256(data).hexdigest()
def write(p,v):p.write_text(json.dumps(v,indent=2,ensure_ascii=False)+'\n',encoding='utf-8')
def norm(p):return os.path.normcase(os.path.normpath(p))
def selected(name):return any(fnmatch.fnmatchcase(name.rsplit('.',1)[-1],pattern) for pattern in patterns)

def parse_zip(path,properties=True,allow_failure=False):
    cases=Counter();jars=set();versions=set();totals=dict(tests=0,failures=0,errors=0,skipped=0);suites=set();failures=[]
    with zipfile.ZipFile(path) as z:
        for name in z.namelist():
            suite=ET.fromstring(z.read(name));assert suite.tag=='testsuite'
            assert suite.get('name') not in suites;suites.add(suite.get('name'))
            for key in totals:totals[key]+=int(suite.get(key,'0'))
            for case in suite.findall('testcase'):
                identity=(case.get('classname'),case.get('name'));cases[identity]+=1
                if case.find('error') is not None or case.find('failure') is not None:failures.append(identity)
            if properties:
                props={p.get('name'):p.get('value') for p in suite.find('properties')}
                jars.update(p for p in props['surefire.test.class.path'].split(';') if p.endswith('.jar'))
                versions.add(props['java.specification.version'])
    assert totals['tests']==sum(cases.values()) and all(v==1 for v in cases.values())
    if allow_failure:
        assert totals==dict(tests=333,failures=0,errors=1,skipped=0)
        assert failures==[('dev.stargenesis.paper.design.SignedArenaImportServiceTest','concurrentImportersCannotReplaceTheSameTargetDraft')]
    else: assert not failures and not any(totals[k] for k in ('failures','errors','skipped'))
    return cases,suites,jars,versions

all_baseline=Counter()
for path in baseline_paths:
    seen,_,_,_=parse_zip(path,False);assert not all_baseline.keys()&seen.keys();all_baseline.update(seen)
assert sum(all_baseline.values())==989
blueprint_baseline=root/'docs/evidence/p10/signed-blueprint-entry/focused-21/reports.zip'
blueprint_cases,_,_,_=parse_zip(blueprint_baseline)
assert len(blueprint_cases-all_baseline)==31
all_baseline=all_baseline|blueprint_cases
baseline_paths.append(blueprint_baseline)
baseline=Counter({case:n for case,n in all_baseline.items() if selected(case[0])})
expected=sum(baseline.values())+29
expected_suites=len({case[0] for case in baseline})+1

if '--verify' not in sys.argv:
    base=read(work/'base.json')['baseCommit']
    assert subprocess.check_output(['git','rev-parse','HEAD'],text=True).strip()==base
    inputs=read(work/'final-21/source-hashes.json')
    assert len(inputs)==353 and inputs==read(work/'final-25/source-hashes.json')==builder.build_input_hashes(root)
    out.mkdir(parents=True,exist_ok=False);(out/'.gitattributes').write_text('* -text -whitespace\n')
    known=read(baseline_root/'runtime-21.json')['dependencySha256'];known={norm(p):v for p,v in known.items()}
    dependencies={};observations={}
    for label in ('focused-21',*labels):
        source=work/label;target=out/label;target.mkdir()
        captured=read(source/'source-hashes.json');result=read(source/'result.json');builder.verify_build_inputs(source/'source',(),captured)
        assert result['sourceUnchanged'] and result['reports']==expected_suites
        if label=='focused-21':
            assert not result['passed'] and result['exitCode']==1
            assert captured.keys()==inputs.keys()
            assert [name for name in captured if captured[name]!=inputs[name]]==['stargenesis-paper/src/test/java/dev/stargenesis/paper/design/SignedArenaImportServiceTest.java']
            with zipfile.ZipFile(target/'source.zip','x',compression=zipfile.ZIP_DEFLATED,compresslevel=6) as z:
                for name,value in sorted(captured.items()):
                    data=(source/'source'/name).read_bytes();assert sha(data)==value;z.writestr(name,data)
        else: assert result['passed'] and result['exitCode']==0 and captured==inputs
        for name in ('result.json','source-hashes.json','maven.log'):shutil.copy2(source/name,target/name)
        with zipfile.ZipFile(target/'reports.zip','x',compression=zipfile.ZIP_DEFLATED,compresslevel=6) as z:
            for p in sorted((source/'reports').rglob('TEST-*.xml')):z.write(p,p.relative_to(source/'reports').as_posix())
        seen,suites,jars,versions=parse_zip(target/'reports.zip',allow_failure=label=='focused-21');observations[label]=seen
        assert sum(seen.values())==expected and len(suites)==expected_suites and all(selected(c) for c in suites)
        assert versions=={label[-2:]} and not baseline-seen
        dependencies[label]={}
        for name in sorted(jars):
            value=sha(Path(name).read_bytes());assert value==known[norm(name)],name
            dependencies[label][name]=value
    assert observations['focused-21']==observations['final-21']==observations['final-25']
    with zipfile.ZipFile(out/'source.zip','x',compression=zipfile.ZIP_DEFLATED,compresslevel=6) as z:
        for name,value in sorted(inputs.items()):
            data=(work/'final-21/source'/name).read_bytes();assert sha(data)==value;z.writestr(name,data)
    write(out/'source-hashes.json',inputs);write(out/'dependencies.json',dependencies)
    previous=read(root/'docs/evidence/p10/signed-blueprint-entry/source-hashes.json')
    changed={name:value for name,value in inputs.items() if previous.get(name)!=value};assert not previous.keys()-inputs.keys()
    checks=[]
    for cmd in ([sys.executable,'scripts/check_boundaries.py'],['git','diff','--check']):
        result=subprocess.run(cmd,capture_output=True,text=True,encoding='utf-8',errors='replace')
        checks.append(dict(command=cmd,exitCode=result.returncode,stdout=result.stdout,stderr=result.stderr));assert result.returncode==0
    write(out/'checks.json',checks)
    for name in ('validate.py','run_when_available.py','evidence.py','admission.jsonl'):shutil.copy2(work/name,out/name)
    for p in work.glob('compression-*'):shutil.copy2(p,out/p.name)
    write(out/'summary.json',dict(recordedAt=datetime.now(timezone.utc).isoformat(),baseCommit=base,
        testsPerJdk=expected,suitesPerJdk=expected_suites,newTests=29,previousRelatedCasesPreserved=sum(baseline.values()),sourceInputs=353,changedInputs=changed,
        archivedOriginalReports=expected_suites*3,newTestCases=sorted(observations['final-21']-baseline),
        baselineReportArchives={p.relative_to(root).as_posix():sha(p.read_bytes()) for p in baseline_paths},
        dependencyJarsCheckedAfterRuns={label:len(values) for label,values in dependencies.items()},
        validationMode=f'FinalJDK21/25 each independently compiled five default modules from identical353 inputs and passed{expected} related cases/{expected_suites} suites. All{sum(baseline.values())} previously tested selected cases retained;29 new cases. InitialJava21 had1 error:concurrency test asserted blueprint error wording instead of actual Arena create-conflict message. Only test assertion changed;initial333 reports/source retained.',
        resourceMode='Serial192MiB heap/128MiB metaspace;1000MiB physical+commit,256MiB disk,no otherJava admission. Six owned completed validation directories NTFS-compressed in three batches,3357+1139+2246 persisted prehashes/sizes unchanged on postcheck. No deletions;free-space fluctuation not attributed solely to compression.',
        scope='Explicit signed Arena ruleset clone to private draft store. Current trusted signature,read/clone license,two command permissions,provenance,create-only CAS,32 drafts and64 author quota. Existing publication requires publicRead,exact licensed dependency closure and independent approval;private imports are not registry entries. Trust/permissions are snapshots;already copied drafts survive future revocation. Missing dependencies stay editable in drafts but block publication. Real temp files,ephemeral keys and strict thread proxies. No server,provider,candidate,acceptance or push.',
        inventoryExpectation=dict(defaultTests=1174,defaultSuites=119,allProfileTests=1232,allProfileSuites=123,fullCurrentRun=False)))
    write(out/'manifest.json',{p.relative_to(out).as_posix():dict(bytes=p.stat().st_size,sha256=sha(p.read_bytes())) for p in out.rglob('*') if p.is_file()})

manifest=read(out/'manifest.json')
assert set(manifest)=={p.relative_to(out).as_posix() for p in out.rglob('*') if p.is_file() and p.name!='manifest.json'}
for name,value in manifest.items():
    data=(out/name).read_bytes();assert len(data)==value['bytes'] and sha(data)==value['sha256'],name
inputs=read(out/'source-hashes.json');assert inputs==builder.build_input_hashes(root) and len(inputs)==353
with zipfile.ZipFile(out/'source.zip') as z:
    assert {name:sha(z.read(name)) for name in z.namelist()}==inputs
    if '--staged' in sys.argv:
        for name in inputs:
            staged=subprocess.check_output(['git','show',':'+name])
            assert staged.replace(b'\r\n',b'\n')==z.read(name).replace(b'\r\n',b'\n'),name
summary=read(out/'summary.json');seen={}
for name,value in summary['baselineReportArchives'].items():assert sha((root/name).read_bytes())==value
for label in labels:
    seen[label],suites,_,versions=parse_zip(out/label/'reports.zip')
    assert sum(seen[label].values())==expected and len(suites)==expected_suites
    assert versions=={label[-2:]} and not baseline-seen[label]
assert seen['final-21']==seen['final-25']
assert [list(case) for case in sorted(seen['final-21']-baseline)]==summary['newTestCases'] and len(summary['newTestCases'])==29
failed,_,_,versions=parse_zip(out/'focused-21/reports.zip',allow_failure=True)
assert versions=={'21'} and failed==seen['final-21']
with zipfile.ZipFile(out/'focused-21/source.zip') as z:
    assert {name:sha(z.read(name)) for name in z.namelist()}==read(out/'focused-21/source-hashes.json')
for label,values in read(out/'dependencies.json').items():
    for name,value in values.items():assert sha(Path(name).read_bytes())==value,name
assert all(check['exitCode']==0 for check in read(out/'checks.json'))
assert read(out/'compression-result.json')['passed'] and len(read(out/'compression-before.json'))==3357
assert read(out/'compression-final21-result.json')['passed'] and len(read(out/'compression-final21-before.json'))==1139
assert read(out/'compression-migration-result.json')['passed'] and len(read(out/'compression-migration-before.json'))==2246
print(json.dumps(dict(passed=True,files=len(manifest),sourceInputs=353,testsPerJdk=expected,newTests=29,archivedOriginalReports=expected_suites*3)))
