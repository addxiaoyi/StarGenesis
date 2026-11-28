from collections import Counter
from datetime import datetime,timezone
from pathlib import Path
import hashlib,json,re,shutil,subprocess,sys,xml.etree.ElementTree as ET,zipfile

root=Path(__file__).resolve().parents[2];work=Path(__file__).resolve().parent
sys.path[:0]=[str(work),str(root/'scripts')]
import build_release_candidate as builder
import dependencies

def read(p):return json.loads(p.read_text(encoding='utf-8-sig'))
def sha(p):return hashlib.sha256(p.read_bytes()).hexdigest()
def cases(s):return Counter((c.get('classname'),c.get('name')) for c in s.findall('testcase'))
def reports(folder):
    return {s.get('name'):s for p in folder.rglob('TEST-*.xml') for s in [ET.parse(p).getroot()]}

profiles=tuple(builder.PROFILES);inputs=builder.build_input_hashes(root,profiles)
assert len(inputs)==395
base=read(work/'base.json')['baseCommit']
assert subprocess.check_output(['git','rev-parse','HEAD'],cwd=root,text=True).strip()==base
default_root=root/'docs/evidence/p11/default-unit-refresh'
default_inputs=read(default_root/'runtime-21.json')['sourceInputs']
assert len(default_inputs)==365 and all(inputs[n]==v for n,v in default_inputs.items())
baseline=read(work/'selected-baseline.json')
old_cases=Counter(tuple(c) for group in baseline.values() for c in group)
assert sum(old_cases.values())==137
expected_negative=set(['managerReplacementDuringSpawnCleansOnlyTheCapturedManager', 'rootReplacementDuringSpawnRejectsEvenWithTheSameManagerAndRegistry', 'registryReplacementDuringSpawnRejectsEvenWithTheSameModel', 'modelReplacementDuringSpawnRejectsEvenWithMatchingMetadata', 'providerDisableDuringSpawnRejectsAndCleansTheReturnedHandle', 'rootReplacementBetweenFramesCannotReuseTheSameManager', 'managerReplacementDuringMovementStopsBeforeTheNextEntity'])
negative=read(work/'negative-21/result.json')
assert not negative['passed'] and negative['exitCode']==1 and negative['tests']==dict(tests=7,failures=7,errors=0,skipped=0)
negative_reports=reports(work/'negative-21/reports')
assert len(negative_reports)==1
negative_inputs=read(work/'negative-21/source-hashes.json')
assert set(negative_inputs)==set(inputs)
assert {n for n in inputs if negative_inputs[n]!=inputs[n]}=={'stargenesis-helstera/src/main/java/dev/stargenesis/helstera/HelsteraProjection.java'}
assert {c.get('name') for s in negative_reports.values() for c in s.findall('testcase')}==expected_negative
assert all(c.find('failure') is not None and 'but nothing was thrown' in c.find('failure').get('message','') for s in negative_reports.values() for c in s.findall('testcase'))
final_cases={};default_reports={};optional_cases={};compiled_counts={}
for jdk in ('21','25'):
    folder=work/f'final-{jdk}';r=read(folder/'result.json')
    assert r['passed'] and r['tests']==dict(tests=152,failures=0,errors=0,skipped=0) and r['reports']==14
    assert read(folder/'source-hashes.json')==inputs
    builder.verify_build_inputs(folder/'source',profiles,inputs)
    current=reports(folder/'reports');assert set(current)==set(baseline)
    seen=Counter(c for s in current.values() for c in cases(s).elements())
    assert old_cases<=seen and sum((seen-old_cases).values())==15
    final_cases[jdk]=seen
    optional=Counter(c for n,s in current.items() if n.startswith(('dev.stargenesis.helstera.','dev.stargenesis.craftengine.','dev.stargenesis.cookery.')) for c in cases(s).elements())
    assert sum(optional.values())==96;optional_cases[jdk]=optional
    prior=Counter();archives={}
    for row in read(default_root/'matrix.json')['batches']:
        if row['jdk']!=jdk:continue
        path=default_root/row['label']/'reports.zip';archives[path.relative_to(root).as_posix()]=sha(path)
        with zipfile.ZipFile(path) as z:
            for n in z.namelist():prior.update(cases(ET.fromstring(z.read(n))))
    assert sum(prior.values())==1272 and not (optional & prior)
    assert (seen-optional)<=prior
    assert sum((prior+optional).values())==1368
    default_reports[jdk]=archives
    compiled=read(folder/'compiled-hashes.json');compiled_counts[jdk]=len(compiled)
    assert all(sha(folder/'source'/n)==v for n,v in compiled.items())
assert final_cases['21']==final_cases['25'] and optional_cases['21']==optional_cases['25']
assert dependencies.capture()==read(work/'final-21/provider-dependencies.json')==read(work/'final-25/provider-dependencies.json')
out=root/'docs/evidence/p10/projection-lifecycle';out.mkdir(parents=True,exist_ok=False)
(out/'.gitattributes').write_text('* -text -whitespace\n',encoding='utf-8')
for name in ('run.py','wait_run.py','archive.py','verify.py','dependencies.py','base.json','selected-baseline.json','admission.jsonl','admission-failure.json'):
    shutil.copy2(work/name,out/name)
for label in ('negative-21','final-21','final-25'):
    src=work/label;dst=out/label;dst.mkdir()
    for name in ('result.json','source-hashes.json','provider-dependencies.json','test-dependencies.json','compiled-hashes.json','maven.log'):
        shutil.copy2(src/name,dst/name)
    with zipfile.ZipFile(dst/'reports.zip','x',zipfile.ZIP_DEFLATED) as z:
        for p in sorted((src/'reports').rglob('TEST-*.xml')):z.write(p,p.relative_to(src/'reports').as_posix())
    with zipfile.ZipFile(dst/'source.zip','x',zipfile.ZIP_DEFLATED) as z:
        for n,v in read(src/'source-hashes.json').items():
            assert sha(src/'source'/n)==v;z.write(src/'source'/n,n)
    with zipfile.ZipFile(dst/'compiled.zip','x',zipfile.ZIP_DEFLATED) as z:
        for n,v in read(src/'compiled-hashes.json').items():
            assert sha(src/'source'/n)==v;z.write(src/'source'/n,n)
changed={}
for name in inputs:
    original=subprocess.check_output(['git','show',base+':'+name],cwd=root)
    if original.replace(b'\r\n',b'\n')!=(root/name).read_bytes().replace(b'\r\n',b'\n'):changed[name]=inputs[name]
assert set(changed)=={'stargenesis-helstera/src/main/java/dev/stargenesis/helstera/HelsteraProjection.java','stargenesis-helstera/src/test/java/dev/stargenesis/helstera/HelsteraProjectionTest.java'}
with zipfile.ZipFile(out/'parent-changed-source.zip','x',zipfile.ZIP_DEFLATED) as z:
    for name in changed:z.writestr(name,subprocess.check_output(['git','show',base+':'+name],cwd=root))
checks=[]
for i,command in enumerate(([sys.executable,'scripts/check_boundaries.py'],['git','diff','--check'])):
    result=subprocess.run(command,cwd=root,stdout=subprocess.PIPE,stderr=subprocess.STDOUT)
    (out/f'check-{i}.log').write_bytes(result.stdout);checks.append(dict(command=command,exitCode=result.returncode));assert result.returncode==0
inventory={}
for module in builder.selected_modules(profiles):
    for p in (root/module/'src/test/java').rglob('*.java'):
        if p.stem.startswith('Test') or p.stem.endswith(('Test','Tests','TestCase')):
            package=re.search(r'^package\s+([^;]+);',p.read_text(encoding='utf-8'),re.M).group(1)
            inventory[package+'.'+p.stem]=p.relative_to(root).as_posix()
assert len(inventory)==128
assert {c[0] for c in prior+optional}==set(inventory)
summary=dict(recordedAt=datetime.now(timezone.utc).isoformat(),baseCommit=base,newTests=15,testsPerJdk=152,suitesPerJdk=14,
    sourceInputs=395,compiledFilesPerJdk=compiled_counts,archivedOriginalReports=29,sourceSha256=changed,
    previousSelectedCasesPreserved=137,newTestCases=sorted(final_cases['21']-old_cases),checks=checks,
    defaultReportArchives=default_reports,testSourceInventory=inventory,
    combined=dict(testsPerJdk=1368,suitesPerJdk=128,defaultTests=1272,optionalTests=96,unchangedDefaultInputs=365,
        defaultEvidence='docs/evidence/p11/default-unit-refresh/summary.json',exactCaseIdentitiesMatchAcrossJdks=True),
    limits=['Both JDK21/25 freshly compile eight modules and pass152 related tests/14 classes,including all96 optional cases. Combined with exact unchanged365-input default1272-case evidence,all1368 current cases/128 classes are covered perJDK. Combined unit coverage,not a new full Maven verify/package or candidate build.', 'Old production with7 new regressions reproduces7 failures;all15 new tests and137 existing related case identities pass after the fix. Sources,compiled outputs,rawXML and exact dependency hashes retained.', 'Projection sessions pin API root,registry,instance manager and model identity. Acquisition,verification,before/after each spawn and movement recheck lifecycle/model/context;returned handles are retained before checks. Failure cleans only captured owners;failed or wrong-thread cleanup keeps handles/reservation for a main-thread retry. Verification shares the mutation reentrancy guard.', 'Checks are bounded observations,not an atomic plugin lifecycle lease or provider side-effect rollback. Cleanup may remain pending;untyped creation failures without a handle retain the original unknown-side-effect boundary. Existing footprint admission remains a bounded check,not a chunk or world lifecycle lease.', 'Uses actual locked Helstera API classes and strict unit proxies;upstream rebuild/tests,Paper entity creation,movement,renderer/resource visuals,Folia and human acceptance were not rerun.', 'Serial192MiB heap/128MiB metaspace/512KiB stacks,1000MiB physical+commit and256MiB disk admission with no otherJava. Runtime guard stops only the owned test tree below256MiB memory,128MiB disk or1200seconds. Resource deferrals retained;other jobs untouched.', 'No server,provider/operator-key deployment,candidate,release,push or phase acceptance. Python/Node production unchanged;their tests not rerun. No deletion in this batch. First JDK25 admission session exited before Java because the system disk was full;no output directory existed. The terminal failure is preserved and the not-started label resumed after capacity recovered.'])
compression=read(work/'compression-result.json');assert compression['passed'] and compression['noDeletion']
servers=read(work/'compression-servers-result.json');assert servers['passed'] and servers['noDeletion']
extra=read(work/'compression-extra-result.json');assert extra['passed'] and extra['noDeletion']
summary['compressionFilesVerified']=compression['filesVerified']+servers['filesVerified']+extra['filesVerified']
summary['limits'].append('Four owned completed validation trees and six historical terminal server-test directories were losslessly NTFS-compressed;all persisted before/after hashes and sizes match. No server was started. System free-space fluctuations are not attributed solely to compression.')
with zipfile.ZipFile(out/'compression.zip','x',zipfile.ZIP_DEFLATED) as z:
    for p in work.glob('compression*'):z.write(p,p.name)
    z.write(work/'compress_completed.py','compress_completed.py')
    z.write(work/'compress_servers.py','compress_servers.py')
    z.write(work/'compress_extra.py','compress_extra.py')
(out/'summary.json').write_text(json.dumps(summary,indent=2)+'\n',encoding='utf-8')
manifest={p.relative_to(out).as_posix():dict(sha256=sha(p),bytes=p.stat().st_size) for p in sorted(out.rglob('*')) if p.is_file()}
(out/'manifest.json').write_text(json.dumps(manifest,indent=2)+'\n',encoding='utf-8')
print(json.dumps(dict(files=len(manifest),testsPerJdk=152,combinedTestsPerJdk=1368,sourceInputs=395)))
