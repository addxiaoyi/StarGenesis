from pathlib import Path
from datetime import datetime,timezone
import hashlib,json,shutil,subprocess,sys,zipfile
r=Path(__file__).resolve().parents[2];w=Path(__file__).resolve().parent
sys.path.insert(0,str(r/'scripts'));import build_release_candidate as b
read=lambda p:json.loads(p.read_text(encoding='utf-8-sig'))
sha=lambda p:hashlib.sha256(p.read_bytes()).hexdigest()
save=lambda p,v:p.write_text(json.dumps(v,indent=2)+'\n',encoding='utf-8')
base=read(w/'base.json');inputs=b.build_input_hashes(r,tuple(b.PROFILES))
assert subprocess.check_output(['git','rev-parse','HEAD'],cwd=r,text=True).strip()==base['commit']
assert inputs==read(w/'related.json')['sourceHashes'] and len(inputs)==411
expected={'negative-21':(6,6),'focused-21':(30,0),'final-21':(147,0),'final-25':(147,0)}
for label,(tests,failures) in expected.items():
 result=read(w/label/'result.json')
 assert result['tests']==dict(tests=tests,failures=failures,errors=0,skipped=0)
 assert result['passed']==(not failures) and result['exitCode']==(1 if failures else 0)
 assert all(result[k] for k in ('sourceUnchanged','dependenciesUnchanged','noJvmDiagnostics','exactCaseInventory','exactClassInventory','consistentReports'))
 assert not result['resourceGuard']['aborted']
 if label!='negative-21':assert read(w/label/'source-hashes.json')==inputs
assert read(w/'final-21/result.json')['cases']==read(w/'final-25/result.json')['cases']
out=r/'docs/evidence/p6/command-authorization';out.mkdir(parents=True,exist_ok=False)
(out/'.gitattributes').write_text('* -text -whitespace\n')
for name in ('archive.py','verify.py','run.py','prepare.py','base.json','baseline.json','negative.json','focused.json','related.json','build-admission.jsonl'):
 shutil.copy2(w/name,out/name)
for src,name in ((r/'.work/rc6-build/safety.py','safety.py'),(r/'.work/factory-storage-admission/dependencies.py','dependencies.py')):
 shutil.copy2(src,out/name)
def archive(path,folder,names):
 with zipfile.ZipFile(path,'x',zipfile.ZIP_DEFLATED) as z:
  for name in names:z.write(folder/name,name)
archive(out/'before-source.zip',w/'before',base['sourceHashes']);save(out/'source-hashes.json',inputs)
for label in expected:
 src,dst=w/label,out/label;dst.mkdir()
 for name in ('result.json','selection.json','source-hashes.json','compiled-hashes.json','test-dependencies.json','provider-dependencies.json','maven.log'):
  shutil.copy2(src/name,dst/name)
 archive(dst/'source.zip',src/'source',read(src/'source-hashes.json'))
 archive(dst/'compiled.zip',src/'source',read(src/'compiled-hashes.json'))
 archive(dst/'reports.zip',src/'reports',sorted(p.relative_to(src/'reports').as_posix() for p in (src/'reports').rglob('TEST-*.xml')))
dep=r/'docs/evidence/p11/unit-refresh-20261129/runtime-21.json';known=read(dep)['dependencySha256']
for label in expected:
 dependencies=read(w/label/'test-dependencies.json');assert dependencies and all(known.get(p)==h==sha(Path(p)) for p,h in dependencies.items())
save(out/'dependency-baseline.json',dict(evidence=dep.relative_to(r).as_posix(),sha256=sha(dep)))
checks=[]
for i,cmd in enumerate(([sys.executable,'scripts/check_boundaries.py'],['git','diff','--check'])):
 check=subprocess.run(cmd,cwd=r,stdout=subprocess.PIPE,stderr=subprocess.STDOUT)
 (out/f'check-{i}.log').write_bytes(check.stdout);assert check.returncode==0;checks.append(dict(command=cmd,exitCode=check.returncode))
save(out/'checks.json',checks)
changed=list(base['sourceHashes'])+['stargenesis-paper/src/test/java/dev/stargenesis/paper/factory/FactoryCommandAuthorizationTest.java']
summary=dict(baseCommit=base['commit'],recordedAt=datetime.now(timezone.utc).isoformat(),newTests=30,oldProductionFailures=6,
 relatedTestsPerJdk=147,relatedClassesPerJdk=11,previousCasesPreserved=117,sourceInputs=411,
 originalReports=sum(read(w/label/'result.json')['reports'] for label in expected),changedSources={n:inputs[n] for n in changed},
 compiledFilesPerJdk={jdk:len(read(w/f'final-{jdk}/compiled-hashes.json')) for jdk in ('21','25')},
 dependencyJarsPerJdk={jdk:len(read(w/f'final-{jdk}/test-dependencies.json')) for jdk in ('21','25')},
 limits=[
  'Actual old controller command bodies unchanged;only package-private construction seam added for negative run.6tests/6failures:revoked queued prune deleted history,step advanced,matches disclosed foreign history,dashboard sent5lines after firstline revocation,invite created invitation,and accept persisted organizations. Prune/reset combined negative test stopped at prune;final success test covers both aliases.',
  'FactoryController uses existing PlayerCommandAccess to recheck original connection/plugin/server/player/region and current factory permission before service entry.Management is required for prune/reset and for an initially privileged matches request;ordinary queries never gain wider scope midqueue.Each response line rechecks same requiredpermissions.5secondwait/30secondstartdeadline,close cancels waiting thenretires connections.',
  'Invite/accept and join restore share actual authorizationroute.Invite verifies both capturedconnections againafter permissionwait;recipient permissions are checkedfornotification.Accept authorizes requester;not a transactionally simultaneous permission checkforallmembers or originalinviter.Start filters original globalonline connection snapshot againbefore operation;reconnected seats do not inherit oldsnapshot.Globalcallbacks andnotifications guardedonce.',
  '30newcases use strict actorregion/global/worker proxies and real service/persistence. Covers successful4playerinvite/accept/start/bid/step/replay,managercleanup andscopedcatalog,revocation/reconnect/contextfaults,schedulerfailure/retirement/timeout/deadline,duplicatedcallbacks,close/fullqueue,notificationpermission/originalconnection,changedstartroster,IOretry,plainboundederrors,argumentcopying,and alreadyenteredcommitboundary.',
  'Authorization is snapshot before service,not atomic permission/connection/storagelease.Once entered,operationmaycommit afterwithdrawal.Lackofreplyisnotfailureproof.No durablerequestreceipt orrequestIDdeduplication.Stateformat,engine,storagebudgetandpermissionsunchanged;no realinventory/economy/provider access.',
  'FinalJDK21/25 independently compiled8modules fromsame411inputs,each147cases/11classes passedwithzero failures/errors/skips,retaining117priorcases.All30newcasesalready passedfocusedJDK21.24originalXML plus source/compiledsnapshots preserved;full1568/134historicalmatrix notcurrentproof.',
  'SerialMaven192MiBheap/128MiBmetaspace/512KiBstack/2CPU.Admission3stable1000MiBphysical+commit/1024MiBdisk/nootherJava;runtime0.25sec384MiBmemory/256MiBdisk/1200sec guardownprocesstreeonly.No guardabort;monitoringnotresource reservationorabsoluteguarantee.',
  'Code and targetedunitvalidationonly.No fullverify/package,candidate,server,realprovider,human/formalrelease acceptance,push,historicalcleanup/compression,or otherprocesschanges.ArenaController remaininghypothesis notchangedinthisbatch.'
 ])
save(out/'summary.json',summary)
save(out/'manifest.json',{p.relative_to(out).as_posix():dict(bytes=p.stat().st_size,sha256=sha(p)) for p in sorted(out.rglob('*')) if p.is_file()})
print(json.dumps(dict(newTests=30,relatedTestsPerJdk=147,originalReports=summary['originalReports'])))
