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
assert inputs==read(w/'related.json')['sourceHashes'] and len(inputs)==412
expected={'negative-21':(8,8),'focused-21':(36,1),'final-21':(259,0),'final-25':(259,0)}
for label,(tests,failures) in expected.items():
 result=read(w/label/'result.json')
 assert result['tests']==dict(tests=tests,failures=failures,errors=0,skipped=0)
 assert result['passed']==(not failures) and result['exitCode']==(1 if failures else 0)
 assert all(result[k] for k in ('sourceUnchanged','dependenciesUnchanged','noJvmDiagnostics','exactCaseInventory','exactClassInventory','consistentReports'))
 assert not result['resourceGuard']['aborted']
 if label.startswith('final'):assert read(w/label/'source-hashes.json')==inputs
assert read(w/'final-21/result.json')['cases']==read(w/'final-25/result.json')['cases']
out=r/'docs/evidence/p8/command-authorization';out.mkdir(parents=True,exist_ok=False)
(out/'.gitattributes').write_text('* -text -whitespace\n')
for name in ('archive.py','verify.py','run.py','prepare.py','base.json','baseline.json','negative.json','focused.json','related.json','build-admission.jsonl','preserved-routes.json'):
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
changed=list(base['sourceHashes'])+['stargenesis-paper/src/test/java/dev/stargenesis/paper/arena/ArenaCommandAuthorizationTest.java']
summary=dict(baseCommit=base['commit'],recordedAt=datetime.now(timezone.utc).isoformat(),newTests=36,oldProductionFailures=8,
 relatedTestsPerJdk=259,relatedClassesPerJdk=21,previousCasesPreserved=223,sourceInputs=412,
 originalReports=sum(read(w/label/'result.json')['reports'] for label in expected),changedSources={n:inputs[n] for n in changed},
 compiledFilesPerJdk={jdk:len(read(w/f'final-{jdk}/compiled-hashes.json')) for jdk in ('21','25')},
 dependencyJarsPerJdk={jdk:len(read(w/f'final-{jdk}/test-dependencies.json')) for jdk in ('21','25')},
 limits=['Original ArenaController handle and subsequent command bodies unchanged for negative8test run;only construction seam added.8failures reproduced:queuedprune aftermanagerrevocation deletedhistory,pass afterbaserevocation persistedpendingaction,4dashboardlinesafterfirstlinewithdrawal,joinrestorerepliedwithoutbasepermission,revokedacceptpersistedroster,revokedinvitecreatedpendinginvitation,and startpermission/inviternameread occurred onglobalregion.', 'Negativefixture temporarilyinstalled strictserverintoBukkitstaticfield andrestoreditaftereachfixture;onlystaleinvitationtestallowedglobalnames toisolateitspermissionfailure.Finalproductionusesthecapturedpluginserver andfinalfixtureusesnostaticBukkitsetup or globalnameexception.P7synchronousauthoring/reviewmethodbodies andmatchservicedispatchunchanged.', 'Match,invite/acceptandloginrestore usesharedPlayerCommandAccess.Originalplugin/server/player/connection/region/currentpermissionrecheckedbeforeworkerentersservice;prunerequiresbaseandmanage.5secpermissionwait,30secstartdeadline includesglobalwait;closecancelswaitingthenretiresconnections.Allcommandreplylines recheckrequestpermissions;notificationtargetrequiresbaseandoriginalconnection.', 'Invitecapturesinitiatorname onitsentityregion;globalcallbackonlylooks up playerandimmutableUUID. Targetdisplayusesprovidedname,notanotherregionsPlayergetName.Invite rechecks bothconnections afterwait. Acceptauthorizesrequesteronly;invitations existing immediatecancelondisconnectstillapplies. Startfilterscapturedonlineconnections beforeoperation.Globalrequest/notificationcallbacks andentitynotifications acceptedonce.', '36newtests useactualcontroller/service/files andstrict playerregion/global/worker proxies.Complete4playerinvite/start/claim/withdraw/round/observe/replay/leave/prune,permissionandcontextfaults,joinrestore,timeout/deadline/latecallbacks,reconnect/fullqueue/close,notifications,staleonlinesnapshot,IOretry,finalactionatomicity,malformedinput,argumentcopyandpostentrycommitboundary.', 'Initialfocused36runhad1fixturefailure: firstclaimtarget0,0wasownbasewithnoneighborandlegallyrejected.Correctedtoadjacent1,0andassertedsealedreply;productionunchanged.Allfirstfailurelogs/source/reportsretained.', 'FinalJDK21/25 independentlycompiled8modules fromsame412inputs;each259cases/21classespassedwithzerofailures/errors/skips,retaining223priorcases.44originalXML preserved. Targetedcoverageonly;historical1568/134fullmatrixnotcurrentproof.', 'Authorizationisasnapshot,notatomicpermission/connection/disklease.Alreadyenteredoperationcancommitafterrevocation/disconnect.No durablerequestreceipt;missingreplyisnotfailedcommitproof.Invitationacceptdoesnotsimultaneouslyauthorizebothplayers.No engine,format,budgetorrealassetbehaviorchanges.', 'SerialMaven192MiBheap/128MiBmetaspace/512KiBstack/2CPU.3stable1000MiBphysical+commit/1024MiBdisk/nootherJavaadmission.Runtime0.25sec384MiBmemory/256MiBdisk/1200secguardownprocesstreeonly.Monitoringnotresource reservationorabsoluteguarantee.', 'Code/targetedunitonly.No fullverify/package,candidate,server,provider,human/formalreleaseacceptance,push,historicalcleanup/compressionorotherprocesschanges.P7directauthoring/reviewcontrollerflowauditremainsseparate.'])
save(out/'summary.json',summary)
save(out/'manifest.json',{p.relative_to(out).as_posix():dict(bytes=p.stat().st_size,sha256=sha(p)) for p in sorted(out.rglob('*')) if p.is_file()})
print(json.dumps(dict(newTests=36,relatedTestsPerJdk=259,originalReports=summary['originalReports'])))
