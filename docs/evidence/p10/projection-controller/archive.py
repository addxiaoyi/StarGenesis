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
assert len(inputs)==396
final_labels={'21':'final-source-21','25':'final-source-25'}
labels=('negative-21','final-21','final-25','final-retry-25','negative-preread-25',*final_labels.values())
production='stargenesis-helstera/src/main/java/dev/stargenesis/helstera/HelsteraProjectionController.java'
test_source='stargenesis-helstera/src/test/java/dev/stargenesis/helstera/HelsteraProjectionControllerTest.java'
base=read(work/'base.json')['baseCommit']
assert subprocess.check_output(['git','rev-parse','HEAD'],cwd=root,text=True).strip()==base
default_root=root/'docs/evidence/p11/default-unit-refresh'
default_inputs=read(default_root/'runtime-21.json')['sourceInputs']
assert len(default_inputs)==365 and all(inputs[n]==v for n,v in default_inputs.items())
baseline=read(work/'selected-baseline.json')
old_cases=Counter(tuple(c) for group in baseline.values() for c in group)
assert sum(old_cases.values())==152
expected_negative=set(['permissionRevokedDuringSnapshotPreventsCreation', 'serviceReplacementDuringSnapshotPreventsCreation', 'disconnectDuringSnapshotPreventsCreationAndReplies', 'reconnectWithTheSameUuidCannotInheritTheOldProjection', 'permissionRevokedDuringTickSnapshotStopsBeforeUpdating', 'sourceReplacementBetweenTicksStopsEvenIfFrameIdentityMatches', 'taskCancellationFailureDoesNotSkipProjectionCleanup'])
negative=read(work/'negative-21/result.json')
assert not negative['passed'] and negative['exitCode']==1 and negative['tests']==dict(tests=7,failures=7,errors=0,skipped=0)
negative_reports=reports(work/'negative-21/reports')
assert len(negative_reports)==1
negative_inputs=read(work/'negative-21/source-hashes.json')
assert set(negative_inputs)==set(inputs)
assert {n for n in inputs if negative_inputs[n]!=inputs[n]}=={production,test_source}
assert {c.get('name') for s in negative_reports.values() for c in s.findall('testcase')}==expected_negative
assert all(c.find('failure') is not None for s in negative_reports.values() for c in s.findall('testcase'))
final_cases={};default_reports={};optional_cases={};compiled_counts={}
for jdk in ('21','25'):
    folder=work/final_labels[jdk];r=read(folder/'result.json')
    assert r['passed'] and r['tests']==dict(tests=173,failures=0,errors=0,skipped=0) and r['reports']==15
    assert read(folder/'source-hashes.json')==inputs
    builder.verify_build_inputs(folder/'source',profiles,inputs)
    current=reports(folder/'reports');assert set(current)==set(baseline)|{'dev.stargenesis.helstera.HelsteraProjectionControllerTest'}
    seen=Counter(c for s in current.values() for c in cases(s).elements())
    assert old_cases<=seen and sum((seen-old_cases).values())==21
    final_cases[jdk]=seen
    optional=Counter(c for n,s in current.items() if n.startswith(('dev.stargenesis.helstera.','dev.stargenesis.craftengine.','dev.stargenesis.cookery.')) for c in cases(s).elements())
    assert sum(optional.values())==117;optional_cases[jdk]=optional
    prior=Counter();archives={}
    for row in read(default_root/'matrix.json')['batches']:
        if row['jdk']!=jdk:continue
        path=default_root/row['label']/'reports.zip';archives[path.relative_to(root).as_posix()]=sha(path)
        with zipfile.ZipFile(path) as z:
            for n in z.namelist():prior.update(cases(ET.fromstring(z.read(n))))
    assert sum(prior.values())==1272 and not (optional & prior)
    assert (seen-optional)<=prior
    assert sum((prior+optional).values())==1389
    default_reports[jdk]=archives
    compiled=read(folder/'compiled-hashes.json');compiled_counts[jdk]=len(compiled)
    assert all(sha(folder/'source'/n)==v for n,v in compiled.items())
assert final_cases['21']==final_cases['25'] and optional_cases['21']==optional_cases['25']
assert all(dependencies.capture()==read(work/label/'provider-dependencies.json') for label in labels)
out=root/'docs/evidence/p10/projection-controller';out.mkdir(parents=True,exist_ok=False)
(out/'.gitattributes').write_text('* -text -whitespace\n',encoding='utf-8')
for name in ('run.py','run_retry.py','wait_run.py','archive.py','verify.py','dependencies.py','base.json','selected-baseline.json','admission.jsonl','legacy-with-injection.java','injection-only.patch'):
    shutil.copy2(work/name,out/name)
for label in labels:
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
diagnostic=out/'javac-diagnostic-25';diagnostic.mkdir()
for name in ('command.json','result.json','javac.log'):
    shutil.copy2(work/'javac-diagnostic-25'/name,diagnostic/name)
changed={}
tracked=set(subprocess.check_output(['git','ls-tree','-r','--name-only',base],cwd=root,text=True).splitlines())
for name in inputs:
    if name not in tracked:
        changed[name]=inputs[name];continue
    original=subprocess.check_output(['git','show',base+':'+name],cwd=root)
    if original.replace(b'\r\n',b'\n')!=(root/name).read_bytes().replace(b'\r\n',b'\n'):changed[name]=inputs[name]
assert set(changed)=={'stargenesis-helstera/src/main/java/dev/stargenesis/helstera/HelsteraProjectionController.java','stargenesis-helstera/src/test/java/dev/stargenesis/helstera/HelsteraProjectionControllerTest.java'}
with zipfile.ZipFile(out/'parent-changed-source.zip','x',zipfile.ZIP_DEFLATED) as z:
    for name in changed:
        if name in tracked:z.writestr(name,subprocess.check_output(['git','show',base+':'+name],cwd=root))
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
assert len(inventory)==129
assert {c[0] for c in prior+optional}==set(inventory)
summary=dict(recordedAt=datetime.now(timezone.utc).isoformat(),baseCommit=base,newTests=21,testsPerJdk=173,suitesPerJdk=15,
    sourceInputs=396,compiledFilesPerJdk=compiled_counts,archivedOriginalReports=67,sourceSha256=changed,
    finalLabels=final_labels,attempts={label:read(work/label/'result.json') for label in labels},
    compilerIssue='Initial final-25 and same-source final-retry-25 failed in Maven in-process javac while formatting an annotated deprecated PlayerQuitEvent constructor diagnostic (UnsharedNameTable.hashes null). Each completed56 upstream tests/10 suites;controller tests did not run. Independent bounded javac compiled those same three test sources with exit0 and a removal warning. The fixture now calls the current three-argument constructor;no warning suppression/compiler upgrade. negative-preread-25 compiled that fixture,then final-source-21/25 both passed. All attempts retained;initial final-21 was172/15 before the additional preread regression.',
    previousSelectedCasesPreserved=152,newTestCases=sorted(final_cases['21']-old_cases),checks=checks,
    defaultReportArchives=default_reports,testSourceInventory=inventory,
    combined=dict(testsPerJdk=1389,suitesPerJdk=129,defaultTests=1272,optionalTests=117,unchangedDefaultInputs=365,
        defaultEvidence='docs/evidence/p11/default-unit-refresh/summary.json',exactCaseIdentitiesMatchAcrossJdks=True),
    limits=['Both JDK21/25 freshly compile eight modules and pass173 related tests/15 classes,including all117 optional cases. Combined with exact unchanged365-input default1272-case evidence,all1389 current cases/129 classes are covered perJDK. Combined unit coverage,not full Maven verify/package or candidate build.', 'Seven new controller regressions fail before the business fix. A further source-admission permission regression fails against the first controller revision,then passes with the preread check. The negative source retains original logic with only an injection constructor,interface-typed fields and package method visibility added;it is NOT byte-identical to HEAD. Exact parent source,seam patch and legacy source are retained. All21 new tests and152 previous selected case identities pass after the fix.', 'Controller pins original Player connection,world and exact snapshot-service registration;rechecks before/after snapshot and projection calls. Invalidated start/update cleans known projection ownership and suppresses stale replies. Duplicate/reentrant start and stale quit events cannot retarget an existing session.', 'Closed host refuses commands/ticks;task cancellation failure cannot skip projection close. Cleanup/status failures retain bounded tracking for retry;world unload is canceled while cleanup remains uncertain. Error replies omit unbounded provider exception text.', 'Checks are bounded observations,not atomic permission/service revocation leases. An already-started provider operation can have effects;cleanup depends on the underlying projection contract. Uses actual API types with strict unit Bukkit/service/task proxies;no actual scheduler/server/world/entity run or human acceptance.', 'Serial192MiB heap/128MiB metaspace/512KiB stacks,1000MiB physical+commit and256MiB disk admission with no otherJava. Runtime guard stops only own test tree below256MiB memory,128MiB disk or1200seconds. Other jobs untouched.', 'No server,provider/operator-key deployment,candidate,release,push or phase acceptance. Python/Node production unchanged;their tests not rerun. No deletion or compression in this batch.'])
(out/'summary.json').write_text(json.dumps(summary,indent=2)+'\n',encoding='utf-8')
manifest={p.relative_to(out).as_posix():dict(sha256=sha(p),bytes=p.stat().st_size) for p in sorted(out.rglob('*')) if p.is_file()}
(out/'manifest.json').write_text(json.dumps(manifest,indent=2)+'\n',encoding='utf-8')
print(json.dumps(dict(files=len(manifest),testsPerJdk=173,combinedTestsPerJdk=1389,sourceInputs=396)))
