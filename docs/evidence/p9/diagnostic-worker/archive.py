from datetime import datetime, timezone
from pathlib import Path
import json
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

destination=root/'docs/evidence/p9/diagnostic-worker'
assert not destination.exists()
expected={'before-21':(2,2,0,1),'focused-21a':(35,0,1,2),'focused-21':(202,0,0,17),
          'full-21':(826,0,0,100),'full-25':(826,0,0,100)}
matrix=read(work/'java25-matrix.json')
assert matrix['passed'] and matrix['sourceUnchanged'] and matrix['exactTestCasesMatchJava21']
assert matrix['tests']==dict(tests=826,failures=0,errors=0,skipped=0) and matrix['reports']==100
for batch in matrix['batches']:
    label=Path(batch['result']).parts[0]
    expected[label]=(batch['tests']['tests'],0,0,batch['reports'])
results={label:read(work/label/'result.json') for label in expected}
failures={}
for label,(tests,failed,errors,count) in expected.items():
    result=results[label]
    assert result['tests']==dict(tests=tests,failures=failed,errors=errors,skipped=0),(label,result)
    assert result['reports']==count and result['sourceUnchanged'] and result['passed']==(failed+errors==0 and label!='full-25')
    if label=='full-25':
        assert result['exitCode']!=0
        assert 'Failed to commit metaspace' in (work/label/'maven.log').read_text(errors='replace')
    assert builder.build_input_hashes(work/label/'source')==read(work/label/'source-hashes.json')
    reports=list((work/label/'reports').rglob('TEST-*.xml'))
    assert len(reports)==count
    assert {key:sum(int(ET.parse(p).getroot().get(key,'0')) for p in reports)
            for key in ('tests','failures','errors','skipped')}==result['tests']
    failures[label]=[case.get('classname')+'.'+case.get('name') for path in reports
                     for case in ET.parse(path).getroot().findall('testcase')
                     if case.find('failure') is not None or case.find('error') is not None]
hashes=read(work/'full-21/source-hashes.json')
assert hashes==read(work/'full-25/source-hashes.json')==read(work/'focused-21/source-hashes.json')==builder.build_input_hashes(root)
assert all(hashes==read(work/Path(batch['result']).parts[0]/'source-hashes.json') for batch in matrix['batches'])
assert len(hashes)==310
old='stargenesis-paper/src/main/java/dev/stargenesis/paper/settlement/SettlementDiagnosticsController.java'
assert (work/'before-21/source'/old).read_bytes()==subprocess.check_output(['git','show','HEAD:'+old],cwd=root)
destination.mkdir(parents=True)
for label in expected:
    target=destination/label
    target.mkdir()
    for name in ('result.json','maven.log','source-hashes.json'):shutil.copy2(work/label/name,target/name)
    with zipfile.ZipFile(target/'reports.zip','x',zipfile.ZIP_DEFLATED) as archive:
        for path in sorted((work/label/'reports').rglob('TEST-*.xml')):archive.write(path,path.relative_to(work/label/'reports').as_posix())
    with zipfile.ZipFile(target/'sources.zip','x',zipfile.ZIP_DEFLATED) as archive:
        for name in read(work/label/'source-hashes.json'):archive.write(work/label/'source'/name,name)
for name in ('validate.py','run_when_available.py','continue_matrix.py','validate_java25_batches.py','java25-matrix.json','archive.py','verify.py','admission.jsonl'):
    shutil.copy2(work/name,destination/name)
for path in (work/'full-25/source').glob('hs_err_pid25192.*'):
    shutil.copy2(path,destination/'full-25'/path.name)
boundary=subprocess.run([sys.executable,'scripts/check_boundaries.py'],cwd=root,capture_output=True,check=True)
(destination/'boundaries.log').write_bytes(boundary.stdout+boundary.stderr)
summary={
    'schemaVersion':1,'recordedAt':datetime.now(timezone.utc).isoformat(),
    'sourceHead':subprocess.check_output(['git','rev-parse','HEAD'],cwd=root,text=True).strip(),
    'workingTreeIncludedChanges':True,'unitChecksPassed':True,'phaseGatesPassed':False,
    'change':'Register read-only settlement diagnostics with a dedicated bounded worker, region/global permission and delivery checks, synchronous polling for RCON/other senders, expiry and shutdown lifecycle.',
    'newTests':23,'sourceInputs':len(hashes),
    'java':{'21':{'result':'full-21/result.json','tests':results['full-21']['tests'],'reports':results['full-21']['reports']},
            '25':{'result':'java25-matrix.json','tests':matrix['tests'],'reports':matrix['reports'],'batched':True,
                  'exactTestCasesMatchJava21':True}},
    'focused':{'result':'focused-21/result.json','tests':202,'reports':17},
    'reproduction':{'result':'before-21/result.json','tests':2,'failures':2,'failedTests':failures['before-21'],
                    'note':'The controller production bytes match sourceHead. Revocation during a file read still disclosed the record; revocation triggered by the first sent line did not suppress remaining fields.'},
    'intermediate':{'result':'focused-21a/result.json','tests':35,'failures':0,'errors':1,'failedTests':failures['focused-21a'],
                    'note':'A test-only worker barrier could be submitted while the one-slot queue was full. The fixture now retries bounded barrier admission without changing production queue limits. Final source also rechecks cached-result expiry and cleans expired responses at handle publication.'},
    'resourceFailure':{'result':'full-25/result.json','jvmError':'full-25/hs_err_pid25192.log',
                       'note':'All826 test cases produced passing XML, but the Java25 reactor exited1 during native metaspace commit exhaustion. This run is not counted as successful. Four fresh serial192MiB-heap batches, each requiring1000MiB free physical/commit memory and no other Java at admission, cover exactly the same test-case names as successful Java21. The original failure and zero-byte dump are retained.'},
    'checks':['Real file read stays off player/global region threads, while permission and output remain on the owning thread; no provider or asset effects',
              'Admission and read-before permission, per-line response permission, disconnect/replacement player, disable/server change, duplicate/retired/wrong-thread callbacks',
              'Queue capacity includes pending responses and pollable results; duplicate polling requests coalesce and immutable parsed queries survive caller array changes',
              'RCON/other senders receive results only within a later synchronous invocation with current permission, exact query matching and no retained sender',
              'Permission wait timeout, expiry before read/after read/before response/at polling retrieval, scheduler null/exception/linkage/rejection',
              'Shutdown wakes permission waits, cancels queued/late responses, retains directory lease for uncooperative reads and prevents early reopening',
              'Missing/invalid/status/tab requests, sanitized errors, response-send failure, actual files unchanged'],
    'scope':'Windows Java21 full-reactor and Java25 four serial batches from fresh isolated copies of five base modules, offline Maven test with forkCount=0. Java25 case identities exactly match Java21; every batch exited0. Actual local files/leases with controlled dedicated region/global/worker threads and Bukkit interface proxies. Plugin lifecycle wiring compiles; no live server run.',
    'limits':['10-second request lifetime and a32-request total bound limit accepted results/retained work; arbitrary underlying filesystem or scheduler/permission callback latency is not forcibly terminated',
              'Expired completed results may remain until a callback, next request or shutdown; retained count remains bounded',
              'Polling cache is shared by exact query among current inspect-permission holders, whose permission already grants all-saga diagnostics; read admission is captured at the synchronous command, result delivery rechecks permission',
              'Permission/context checks are not an atomic authorization lease; already sent text cannot be recalled',
              'Diagnostics worker leases its own subdirectory, not the future review/execution worker directory; it reads atomic snapshots without saga execution locks',
              'Actual Paper/Folia scheduler and RCON integration, optional bridges, candidate/SBOM, real providers, human and formal release acceptance were not run; settlement execution remains disabled']}
(destination/'summary.json').write_text(json.dumps(summary,ensure_ascii=False,indent=2)+'\n',encoding='utf-8')
manifest={p.relative_to(destination).as_posix():{'bytes':p.stat().st_size,'sha256':builder.sha256(p)} for p in sorted(destination.rglob('*')) if p.is_file()}
(destination/'manifest.json').write_text(json.dumps({'files':manifest},indent=2)+'\n',encoding='utf-8')
print(json.dumps({'files':len(manifest),'reports':sum(row['reports'] for row in results.values()),'sourceInputs':len(hashes),'bytes':sum(row['bytes'] for row in manifest.values())}))
