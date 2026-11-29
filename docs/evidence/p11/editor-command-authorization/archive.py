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
assert inputs==read(w/'related.json')['sourceHashes'] and len(inputs)==414
expected={'negative-21':(20,20),'final-21':(547,0),'final-25':(547,0)}
for label,(tests,failures) in expected.items():
 result=read(w/label/'result.json')
 assert result['tests']==dict(tests=tests,failures=failures,errors=0,skipped=0)
 assert result['passed']==(not failures) and result['exitCode']==(1 if failures else 0)
 assert all(result[k] for k in ('sourceUnchanged','dependenciesUnchanged','noJvmDiagnostics','exactCaseInventory','exactClassInventory','consistentReports'))
 assert not result['resourceGuard']['aborted']
 if label.startswith('final'):assert read(w/label/'source-hashes.json')==inputs
assert read(w/'final-21/result.json')['cases']==read(w/'final-25/result.json')['cases']
out=r/'docs/evidence/p11/editor-command-authorization';out.mkdir(parents=True,exist_ok=False)
(out/'.gitattributes').write_text('* -text -whitespace\n')
for name in ('archive.py','verify.py','run.py','run-negative.py','prepare.py','base.json','baseline.json','negative.json','focused.json','related.json','build-admission.jsonl'):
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
changed=list(base['sourceHashes'])+['stargenesis-paper/src/main/java/dev/stargenesis/paper/runtime/EditorCommandAccess.java']
summary=dict(baseCommit=base['commit'],recordedAt=datetime.now(timezone.utc).isoformat(),newTests=36,oldProductionFailures=20,
 relatedTestsPerJdk=547,relatedClassesPerJdk=43,previousCasesPreserved=511,sourceInputs=414,
 originalReports=sum(read(w/label/'result.json')['reports'] for label in expected),changedSources={n:inputs[n] for n in changed},
 compiledFilesPerJdk={jdk:len(read(w/f'final-{jdk}/compiled-hashes.json')) for jdk in ('21','25')},
 dependencyJarsPerJdk={jdk:len(read(w/f'final-{jdk}/test-dependencies.json')) for jdk in ('21','25')},
 limits=[
  'Original handle and all subsequent command bodies are byte-equivalent during the negative run; only non-null Plugin field and constructor seams changed. Twenty new cases failed, ten per controller: disabled/offline/replaced contexts wrote, wrong-region permission access, permission lookup/unexpected writer/reply failures escaped, revocation did not stop replies, IO paths and unbounded text reached players.',
  'EditorCommandAccess checks plugin/server/original Player/UUID/online/owning region and service-open state, then base permission. Every response repeats context and permission checks; any observed loss or delivery failure permanently stops this command response. A new command reauthorizes independently.',
  'All blueprint/program private operation bodies are identical after replacing Player parameters with EditorCommandAccess. Interpreter, simulation, edit sessions, persistent authorization, quotas, locks, codecs, files and hashes are unchanged. No additional worker, scheduling or IO timeout.',
  'Thirty-six new cases plus all30 existing direct-controller cases use strict entity-region Player/server/plugin proxies and real stores/interpreters/files. Existing flow cases retain identities and behavioral assertions; IO message expectations now use fixed text, and stopped controllers suppress responses.',
  'Writer seams inject pre-write IOException or unexpected runtime failures. Player IO responses are fixed and details remain in logs; expected state/argument/security errors are sanitized to512 code points. Delivery failure cannot replay or roll back successful storage. Committed writes persist after permission loss or Player replacement.',
  'JDK21/25 independently compile eight modules from414 identical inputs;547 cases/43classes pass on each,retaining511 prior cases.88 original XML reports include the20-failure negative run and both successful finals. No intermediate failing final run.',
  'Authorization is an entry/reply snapshot,not an atomic permission/storage lease. Already entered or lock-waiting operations can finish after withdrawal,disconnect or close. Connection identity is the current server Player object; normal quit listener still clears unsaved sessions. No durable receipt; absent reply does not imply absent commit.',
  'Serial Maven192MiB heap/128MiB metaspace/512KiB stack/2CPU. Three stable admission samples require1000MiB physical/commit,1024MiBdisk,zero otherJava. Guard polls0.25s at384MiBmemory/256MiBdisk/1200s and controls only its child tree. Monitoring is not resource reservation.',
  'Code/targeted units only. Historical complete1568/134 at405inputs remains historical;current414inputs have not had a complete matrix refresh. No package/candidate/server/provider/human/formal-release acceptance,push,historical cleanup/compression or other process intervention.'
 ])
save(out/'summary.json',summary)
save(out/'manifest.json',{p.relative_to(out).as_posix():dict(bytes=p.stat().st_size,sha256=sha(p)) for p in sorted(out.rglob('*')) if p.is_file()})
print(json.dumps(dict(newTests=36,relatedTestsPerJdk=547,originalReports=summary['originalReports'])))
