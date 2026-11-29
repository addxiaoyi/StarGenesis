from pathlib import Path
from datetime import datetime, timezone
import hashlib,json,shutil,subprocess,sys,zipfile
r=Path(__file__).resolve().parents[2];w=Path(__file__).resolve().parent
sys.path.insert(0,str(r/'scripts'));import build_release_candidate as b
read=lambda p:json.loads(p.read_text(encoding='utf-8-sig'))
sha=lambda p:hashlib.sha256(p.read_bytes()).hexdigest()
save=lambda p,v:p.write_text(json.dumps(v,indent=2)+'\n',encoding='utf-8')
base=read(w/'base.json');inputs=b.build_input_hashes(r,tuple(b.PROFILES))
assert subprocess.check_output(['git','rev-parse','HEAD'],cwd=r,text=True).strip()==base['commit']
assert inputs==read(w/'related.json')['sourceHashes'] and len(inputs)==416
expected={'negative-21':(17,17),'focused-21':(17,0),'expanded-21':(46,0),'final-21':(743,0),'final-25':(743,0)}
for label,(tests,failures) in expected.items():
 result=read(w/label/'result.json')
 assert result['tests']==dict(tests=tests,failures=failures,errors=0,skipped=0)
 assert result['passed']==(not failures) and result['exitCode']==(1 if failures else 0)
 assert all(result[k] for k in ('sourceUnchanged','dependenciesUnchanged','noJvmDiagnostics','exactCaseInventory','exactClassInventory','consistentReports'))
 assert not result['resourceGuard']['aborted']
 if label.startswith('final'):assert read(w/label/'source-hashes.json')==inputs
assert read(w/'final-21/result.json')['cases']==read(w/'final-25/result.json')['cases']
out=r/'docs/evidence/p1/command-lifecycle';out.mkdir(parents=True,exist_ok=False)
(out/'.gitattributes').write_text('* -text -whitespace\n')
for name in ('archive.py','verify.py','run.py','prepare.py','base.json','baseline.json','negative.json','focused.json','expanded.json','related.json','build-admission.jsonl'):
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
changed=list(base['sourceHashes'])+['stargenesis-paper/src/main/java/dev/stargenesis/paper/lab/LabPlayerAccess.java','stargenesis-paper/src/test/java/dev/stargenesis/paper/lab/LabControllerTest.java']
summary=dict(baseCommit=base['commit'],recordedAt=datetime.now(timezone.utc).isoformat(),newTests=50,oldProductionFailures=17,
 relatedTestsPerJdk=743,relatedClassesPerJdk=50,previousCasesPreserved=693,sourceInputs=416,
 originalReports=sum(read(w/label/'result.json')['reports'] for label in expected),changedSources={n:inputs[n] for n in changed},
 compiledFilesPerJdk={jdk:len(read(w/f'final-{jdk}/compiled-hashes.json')) for jdk in ('21','25')},
 dependencyJarsPerJdk={jdk:len(read(w/f'final-{jdk}/test-dependencies.json')) for jdk in ('21','25')},
 limits=[
  'Negative17 run preserves original controller methods after isAvailable, except equivalent menu-factory invocation and tick visibility. Construction seams inject Plugin,real worker/persistence,menu inventories and icons. Original LabMenu render logic preserved for negative run. Strict negative fixture installs/restores Bukkit server only for original close static call; final production and fixture use captured server with no static setup.',
  'Seventeen cases fail on old routes: disabled/offline/replaced/wrong-region/permission-exception entry; revoked pending start overwrites previous evidence; help/status/reply delivery; revoked render; stale button and retired view; scheduler/render/cancel failures; unexpected stop arguments. Failed original17,focused17 pass,expanded46 pass,and final50 test revisions preserved.',
  'LabPlayerAccess captures original plugin/server/Player/UUID/scheduler. Synchronous entry and every plain512-codepoint response check permission,connection and region. Worker initializes NEW/RESUME/REPLAY only after an entity-region authorization,5second wait and30second start deadline including original request delay. Stop/quit/close cancels waiting; duplicate/null/retired/throwing/late callbacks cannot initialize.',
  'Initial acceptance reply now says request received. Four-active and64-retained budgets remain. Already initialized command-only experiments continue until normal stop/quit/close; no continuous per-tick permission lease. Menu permission loss retires the display and requests checkpoint stop. Entered capacity forecasts/storage can complete after a later withdrawal; no atomic permission/storage lease.',
  'Paper menu callbacks/actions require current menu/session/original Player and permission. Old-view retirement cannot stop a replacement for the same session. All click/drag transfer paths remain cancelled. Menu text is bounded plain text. Scheduling/open/render failures request safe stop; null/duplicate/late buttons do not start sessions.',
  'Cleanup marks retirement and requests stop before cancellation. Cancellation errors are logged while inventory cleanup/checkpoint continues; callbacks of cancelled/stale/closed menus do no work. Entity retirement touches no inventory and retains tracking for safe Paper cleanup. Failed clear retains menu,blocks replacement,and keeps isStopped false after worker exit; repeated close retries inventory cleanup.',
  'Shutdown uses PersistentWorker final-checkpoint slot; checks active authorization waits before drain. Failed checkpoint retains previous file and keeps shutdownSaved false. Experiment/persistence/capacity/schema/engine code unchanged. Pre-initialization stop preserves previous evidence,failed saves freeze/retry,read-only replay unchanged.',
  'Fifty direct-controller cases use actual LabExperiment,LabPersistence,capacity admission,worker/files and real event objects; owning-region Player/scheduler/Inventory proxies record full LabMenu slots and icon/lore arguments. IconFactory returns null ItemStacks: actual Bukkit item metadata,client visuals and real server scheduling are not verified. Startup plugin registration/periodic timing are outside injected-constructor unit scope.',
  'JDK21/25 independently compile eight modules from416 identical inputs and each pass743 cases/50classes,retaining693 previous cases.103 original XML include negative17,focused17,expanded46 and twofinal743 runs. These targeted units do not refresh historical full1568/134 matrix at405inputs.',
  'Maven192MiB heap/128MiB metaspace/512KiB stack/2CPU;3stable1000MiB physical+commit/1024MiB disk/nootherJava admission. Own-tree runtime guard0.25s polling,384MiBmemory/256MiBdisk/1200s. A separate bounded javap API inspection ran during expanded validation;no other chat processes altered. No resource reservation or absolute OOM guarantee.',
  'No package/candidate/server/provider/player/formal-release acceptance,push,cleanup/compression or external process intervention. Actual acceptance deferred by user. Full P0-P11 requirement/evidence closure still unproven.'
 ])
save(out/'summary.json',summary)
save(out/'manifest.json',{p.relative_to(out).as_posix():dict(bytes=p.stat().st_size,sha256=sha(p)) for p in sorted(out.rglob('*')) if p.is_file()})
print(json.dumps(dict(newTests=50,relatedTestsPerJdk=743,originalReports=summary['originalReports'])))
