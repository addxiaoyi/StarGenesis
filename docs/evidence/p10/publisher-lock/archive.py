from collections import Counter
from datetime import datetime, timezone
from pathlib import Path
import hashlib
import json
import re
import shutil
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile

root=Path(__file__).resolve().parents[2]
work=Path(__file__).resolve().parent
sys.path.insert(0,str(root/'scripts'))
import build_release_candidate as builder
def read(path): return json.loads(path.read_text(encoding='utf-8-sig'))
def sha(path): return hashlib.sha256(path.read_bytes()).hexdigest()
def cases(suite): return Counter((c.get('classname'),c.get('name')) for c in suite.findall('testcase'))
base=read(work/'base.json')['baseCommit']
inputs=read(work/'focused-21/source-hashes.json')
before=read(work/'before-21-retry/source-hashes.json')
assert inputs==builder.build_input_hashes(root)==read(work/'focused-25/source-hashes.json')
assert len(inputs)==len(before)==318 and inputs.keys()==before.keys()
runtime='stargenesis-paper/src/main/java/dev/stargenesis/paper/design/PublisherKeyStore.java'
test='stargenesis-paper/src/test/java/dev/stargenesis/paper/design/PublisherTrustLockTest.java'
process='stargenesis-paper/src/test/java/dev/stargenesis/paper/design/PublisherLockProcess.java'
assert {name for name in inputs if inputs[name]!=before[name]}=={runtime}
assert subprocess.check_output(['git','show',base+':'+runtime],cwd=root).replace(b'\r\n',b'\n')==(work/'before-21-retry/source'/runtime).read_bytes().replace(b'\r\n',b'\n')
checks=read(work/'checks.json');assert all(row['exitCode']==0 for row in checks['checks'])
assert checks['sourceSha256']=={name:inputs[name] for name in (runtime,test,process)}
compression=read(work/'compression-retry.json')
assert not compression['passed'] and compression['compactExitCode']==0
compression_verify=read(work/'compression-retry-verify.json')
assert compression_verify['passed'] and not compression_verify['failures']
assert compression_verify['checkedFiles']==len(read(work/'compression-retry-before.json'))==551
classes=['PublisherTrustLockTest','PublisherTrustConcurrencyTest','PublisherKeyStoreTest','PublisherTrustLifecycleTest',
         'PublisherHistoryMigrationTest','SignedDesignPackageStoreConcurrencyTest','SignedDesignPackageStoreTest']
selected=['dev.stargenesis.paper.design.'+name for name in classes]
previous=root/'docs/evidence/p10/trust-history'
baseline=Counter()
with zipfile.ZipFile(previous/'java21-operations/reports.zip') as archive:
    for name in archive.namelist():
        suite=ET.fromstring(archive.read(name))
        if suite.get('name') in selected:baseline.update(cases(suite))
assert sum(baseline.values())==42
methods=re.findall(r'@Test\s+void\s+(\w+)\s*\(', (root/test).read_text(encoding='utf-8'))
assert len(methods)==len(set(methods))==10
out=root/'docs/evidence/p10/publisher-lock';out.mkdir(parents=True,exist_ok=False)
(out/'.gitattributes').write_text('* -text -whitespace\n',encoding='utf-8',newline='\n')
all_cases={};report_count=0
for label in ('before-21-retry','focused-21','focused-25'):
    src=work/label;result=read(src/'result.json');expected=before if label=='before-21-retry' else inputs
    assert read(src/'source-hashes.json')==expected
    builder.verify_build_inputs(src/'source',(),expected)
    reports=sorted((src/'reports').rglob('TEST-*.xml'));totals={key:0 for key in ('tests','failures','errors','skipped')};seen=Counter();suites=set()
    for path in reports:
        suite=ET.parse(path).getroot();assert suite.get('name') not in suites
        suites.add(suite.get('name'));seen.update(cases(suite))
        for key in totals:totals[key]+=int(suite.get(key,'0'))
    assert result['tests']==totals and result['sourceUnchanged'] and result['reports']==len(reports)
    if label=='before-21-retry':
        assert totals==dict(tests=3,failures=3,errors=0,skipped=0) and result['exitCode']==1 and not result['passed']
    else:
        assert totals==dict(tests=52,failures=0,errors=0,skipped=0) and result['exitCode']==0 and result['passed']
        assert suites==set(selected) and baseline<=seen and sum((seen-baseline).values())==10
        assert {method for cls,method in seen if cls==selected[0]}==set(methods)
    all_cases[label]=seen;report_count+=len(reports)
    target=out/label;target.mkdir()
    for name in ('result.json','source-hashes.json','maven.log'):shutil.copy2(src/name,target/name)
    with zipfile.ZipFile(target/'reports.zip','x',zipfile.ZIP_DEFLATED) as archive:
        for path in reports:archive.write(path,path.relative_to(src/'reports').as_posix())
assert all_cases['focused-21']==all_cases['focused-25'] and all_cases['before-21-retry']<=all_cases['focused-21']
assert report_count==15
for label,name,hashes in (('before-21-retry','before-source.zip',before),('focused-21','source.zip',inputs)):
    with zipfile.ZipFile(out/name,'x',zipfile.ZIP_DEFLATED) as archive:
        for n,digest in hashes.items():
            file=work/label/'source'/n;assert sha(file)==digest;archive.write(file,n)
failed=work/'before-21';assert (failed/'source-hashes.json').stat().st_size==0 and not (failed/'maven.log').exists()
(out/'before-21').mkdir();shutil.copy2(failed/'source-hashes.json',out/'before-21/source-hashes.json')
for name in ('base.json','checks.json','check-0.log','admission.jsonl','validate.py','run_when_available.py','archive.py','verify.py','setup-failures.json','compress_completed.py',
             'compress_completed_retry.py','compression-retry.json','compression-retry-before.json','compression-retry.log',
             'verify_compression_retry.py','compression-retry-verify.json'):
    shutil.copy2(work/name,out/name)
summary=dict(recordedAt=datetime.now(timezone.utc).isoformat(),baseCommit=base,newTests=10,selectedSuites=selected,
             testsPerJdk=52,reportsPerJdk=7,archivedReports=15,sourceInputs=318,sourceSha256={name:inputs[name] for name in (runtime,test,process)},
             exactTestCasesMatchAcrossJdks=True,
             oldImplementation=dict(tests=3,failures=3,errors=0,skipped=0,exitCode=1,scope='OriginalPublisherKeyStore at parent commit plus final10-case new suite/helper. Only3 selected cases ran and failed:foreign concurrent operation did not wait;foreign same-thread reentry threw unchecked overlap;foreign other-directory nesting was admitted.'),
             change='Publisher trust locking uses canonical directory identities shared across classloaders. A cross-runtime thread marker rejects foreign nested trust access before opening another lock descriptor. Existing .publisher.lock remains the OS protocol. Same-runtime same-directory reentry remains allowed and all ownership markers release in finally.',
             limits=['BothWindowsMicrosoftJDK21/25 independently compiled five base modules and ran52 tests in7 relevant suites. Existing42 selected identities remain unchanged, plus10 new. No full default suite,optional bridges,candidate,server or phase acceptance.',
                     'Two independentJVM cases perJDK contend using raw original .publisher.lock protocol and require publication before acquisition. ThisWindows observation does not provePOSIX behavior;the tests contain aPOSIX parent-symlink alias path for futureLinuxCI, which was not run or pushed here.',
                     'Canonical Windows case aliases are tested locally. External concurrent directory/lock replacement and mixed old/new implementations in the sameJVM are unsupported. Locks govern cooperating writers and do not guarantee latency,filesystem durability or plugin hot-reload acceptance.',
                     'Initial before-21 setup failed with disk exhaustion before Maven/test launch;source-hashes.json empty and copied source unverified. A separate fresh before-21-retry is the actual negative regression.',
                     'Compression of historical .work/radio-lifecycle-live returned0 but posthash verification failed on no-space;334 prehashes were held only in memory and were not preserved. Do not claim successful full hash verification. Three other planned compression folders were not reached. Attempt to remove only this turn failed-source copy was auto-rejected;no deletion executed or retried.',
                     'A separate compression of completed .work/match-admin-validated persisted551 file hashes/lengths before compact;the initial posthash read failed with no-space. After host space recovered, a separate read-only verification compared all551 files and lengths with the persisted prehashes successfully. No files were deleted. Host changes also affected free space;do not attribute the full observed increase to compression.',
                     'Serial192MiB Maven heap,128MiB metaspace;1000MiB physical/commit,256MiB disk,no otherJava at admission. Other host activity changed resource availability after admission.',
                     'Module boundaries passed. Python/Node production code unchanged;their suites not rerun. Default938 tests/106 suites and all-profile982/110 are future inventory expectations only.'])
(out/'summary.json').write_text(json.dumps(summary,indent=2,ensure_ascii=False)+'\n',encoding='utf-8')
manifest={path.relative_to(out).as_posix():dict(sha256=sha(path),bytes=path.stat().st_size) for path in sorted(out.rglob('*')) if path.is_file()}
(out/'manifest.json').write_text(json.dumps(manifest,indent=2)+'\n')
print(json.dumps(dict(files=len(manifest),reports=report_count,testsPerJdk=52,newTests=10,sourceInputs=318)))
