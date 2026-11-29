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
assert inputs==read(w/'related.json')['sourceHashes'] and len(inputs)==413
expected={'negative-21':(12,12),'final-21':(295,0),'final-25':(295,0)}
for label,(tests,failures) in expected.items():
 result=read(w/label/'result.json')
 assert result['tests']==dict(tests=tests,failures=failures,errors=0,skipped=0)
 assert result['passed']==(not failures) and result['exitCode']==(1 if failures else 0)
 assert all(result[k] for k in ('sourceUnchanged','dependenciesUnchanged','noJvmDiagnostics','exactCaseInventory','exactClassInventory','consistentReports'))
 assert not result['resourceGuard']['aborted']
 if label.startswith('final'):assert read(w/label/'source-hashes.json')==inputs
assert read(w/'final-21/result.json')['cases']==read(w/'final-25/result.json')['cases']
out=r/'docs/evidence/p7/draft-command-flows';out.mkdir(parents=True,exist_ok=False)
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
changed=list(base['sourceHashes'])+['stargenesis-paper/src/test/java/dev/stargenesis/paper/arena/ArenaDraftCommandTest.java']
summary=dict(baseCommit=base['commit'],recordedAt=datetime.now(timezone.utc).isoformat(),newTests=36,oldProductionFailures=12,
 relatedTestsPerJdk=295,relatedClassesPerJdk=22,previousCasesPreserved=259,sourceInputs=413,
 originalReports=sum(read(w/label/'result.json')['reports'] for label in expected),changedSources={n:inputs[n] for n in changed},
 compiledFilesPerJdk={jdk:len(read(w/f'final-{jdk}/compiled-hashes.json')) for jdk in ('21','25')},
 dependencyJarsPerJdk={jdk:len(read(w/f'final-{jdk}/test-dependencies.json')) for jdk in ('21','25')},
 limits=[
  'Twelve new tests failed on unchanged production: disabled/offline/replaced contexts still wrote drafts; wrong region accessed Player permissions; revoked base/review permissions did not stop multi-line replies; IO paths and unsafe/unbounded text reached players; reply, unexpected writer and permission lookup failures escaped.',
  'P7 synchronous draft commands now check original plugin/server/player/connection/online/region and base permission at entry. Shared PlayerCommandAccess checks every reply; review responses also require reviewer permission except author-owned status. Review rejection denial only reveals required permission.',
  'Player responses are plain text bounded to 512 code points. IO and unexpected runtime failures are logged and use fixed player messages. Expected validation errors are sanitized. Persisted review reasons and hashes are unchanged; only display is sanitized.',
  'Thirty-six direct controller tests use strict owning-region Player proxies and real sessions/stores/files. Cover author editing/publication/cloning, editor scope/revocation/conflicts, dirty close/undo, independent reviews, rejected versions, pinned dependencies, create/clone/save/submit/decision/publication IO retries, quit/restart and post-write revocation.',
  'Existing EntryWriter seam injects IO errors before atomic writes. This is command/storage unit evidence, not OS disk failure or server acceptance. Approved review and publication remain separate atomic files; only the original approving reviewer may resume publication.',
  'Each JDK independently compiles eight modules from identical 413 inputs and passes 295 cases/22 classes with zero failures/errors/skips, preserving all 259 prior related cases. Negative run and both finals are retained: 45 original XML reports.',
  'P8 match methods, constructor/listener/close/quit logic, storage formats, workspace logic, quotas, hash/CAS and directory locks are unchanged. Only ArenaController and the new ArenaDraftCommandTest differ between production snapshots.',
  'Authorization is a synchronous entry/reply snapshot, not an atomic permission/storage lease. Waiting/entered writes may complete after revocation, disconnect or close. Local revoked-editor unsaved work remains readable/discardable; storage still rechecks persisted authorization and hash. No durable command receipt, asynchronous P7 worker or new timeout.',
  'Serial Maven: 192 MiB heap,128 MiB metaspace,512 KiB stack,2 CPU. Admission: three stable samples with 1000 MiB physical/commit and1024 MiB disk,zero other Java. Guard polls every0.25s,384 MiB memory,256 MiB disk,1200s,own process tree only. Monitoring is not resource reservation.',
  'Code and targeted units only. Historical 1568/134 full matrix at405inputs is not current proof. No full verify/package,candidate,server,provider,human/formal-release acceptance,push,deletion/compression or other-process changes.'
 ])
save(out/'summary.json',summary)
save(out/'manifest.json',{p.relative_to(out).as_posix():dict(bytes=p.stat().st_size,sha256=sha(p)) for p in sorted(out.rglob('*')) if p.is_file()})
print(json.dumps(dict(newTests=36,relatedTestsPerJdk=295,originalReports=summary['originalReports'])))
