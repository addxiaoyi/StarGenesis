from pathlib import Path
from datetime import datetime, timezone
import hashlib,json,shutil,subprocess,sys,zipfile

root=Path(__file__).resolve().parents[2];work=Path(__file__).resolve().parent
sys.path.insert(0,str(root/'scripts'));import build_release_candidate as builder
read=lambda p:json.loads(p.read_text(encoding='utf-8-sig'))
sha=lambda p:hashlib.sha256(p.read_bytes()).hexdigest()
save=lambda p,v:p.write_text(json.dumps(v,indent=2)+'\n',encoding='utf-8')
base=read(work/'base.json');inputs=builder.build_input_hashes(root,tuple(builder.PROFILES))
assert subprocess.check_output(['git','rev-parse','HEAD'],cwd=root,text=True).strip()==base['commit']
assert inputs==read(work/'related.json')['sourceHashes'] and len(inputs)==410
labels=('negative-21','focused-21','final-21','final-25')
expected={'negative-21':(3,3),'focused-21':(46,1),'final-21':(252,0),'final-25':(252,0)}
for label,(tests,failures) in expected.items():
 result=read(work/label/'result.json')
 assert result['tests']==dict(tests=tests,failures=failures,errors=0,skipped=0)
 assert result['passed']==(failures==0) and result['exitCode']==(1 if failures else 0)
 assert result['sourceUnchanged'] and result['dependenciesUnchanged'] and result['noJvmDiagnostics'] and not result['resourceGuard']['aborted']
 if label.startswith('final'):assert read(work/label/'source-hashes.json')==inputs
assert read(work/'final-21/result.json')['cases']==read(work/'final-25/result.json')['cases']
out=root/'docs/evidence/p5/command-authorization';out.mkdir(parents=True,exist_ok=False)
(out/'.gitattributes').write_text('* -text -whitespace\n')
for name in ('archive.py','verify.py','run.py','prepare.py','base.json','baseline.json','negative.json','focused.json','related.json','build-admission.jsonl','extraction-check.json'):
 shutil.copy2(work/name,out/name)
for src,name in ((root/'.work/rc6-build/safety.py','safety.py'),(root/'.work/factory-storage-admission/dependencies.py','dependencies.py')):
 shutil.copy2(src,out/name)
def zip_files(path,folder,names):
 with zipfile.ZipFile(path,'x',zipfile.ZIP_DEFLATED) as z:
  for name in names:z.write(folder/name,name)
zip_files(out/'before-source.zip',work/'before',base['sourceHashes'])
save(out/'source-hashes.json',inputs)
for label in labels:
 src,dst=work/label,out/label;dst.mkdir()
 for name in ('result.json','selection.json','source-hashes.json','compiled-hashes.json','test-dependencies.json','provider-dependencies.json','maven.log'):
  shutil.copy2(src/name,dst/name)
 zip_files(dst/'source.zip',src/'source',read(src/'source-hashes.json'))
 zip_files(dst/'compiled.zip',src/'source',read(src/'compiled-hashes.json'))
 zip_files(dst/'reports.zip',src/'reports',sorted(p.relative_to(src/'reports').as_posix() for p in (src/'reports').rglob('TEST-*.xml')))
dependency_baseline=root/'docs/evidence/p11/unit-refresh-20261129/runtime-21.json';known=read(dependency_baseline)['dependencySha256']
for label in labels:
 dependencies=read(work/label/'test-dependencies.json')
 assert dependencies and all(known.get(p)==h==sha(Path(p)) for p,h in dependencies.items())
save(out/'dependency-baseline.json',dict(evidence=dependency_baseline.relative_to(root).as_posix(),sha256=sha(dependency_baseline)))
checks=[]
for index,command in enumerate(([sys.executable,'scripts/check_boundaries.py'],['git','diff','--check'])):
 check=subprocess.run(command,cwd=root,stdout=subprocess.PIPE,stderr=subprocess.STDOUT)
 (out/f'check-{index}.log').write_bytes(check.stdout);assert check.returncode==0
 checks.append(dict(command=command,exitCode=check.returncode))
save(out/'checks.json',checks)
changed=list(base['sourceHashes'])+[
 'stargenesis-paper/src/main/java/dev/stargenesis/paper/runtime/PlayerCommandAccess.java',
 'stargenesis-paper/src/test/java/dev/stargenesis/paper/ecology/EcologyCommandAuthorizationTest.java']
summary=dict(baseCommit=base['commit'],recordedAt=datetime.now(timezone.utc).isoformat(),newTests=23,
 oldProductionFailures=3,relatedTestsPerJdk=252,relatedClassesPerJdk=28,previousCasesPreserved=229,
 sourceInputs=len(inputs),originalReports=sum(read(work/label/'result.json')['reports'] for label in labels),
 changedSources={name:inputs[name] for name in changed},
 compiledFilesPerJdk={jdk:len(read(work/f'final-{jdk}/compiled-hashes.json')) for jdk in ('21','25')},
 dependencyJarsPerJdk={jdk:len(read(work/f'final-{jdk}/test-dependencies.json')) for jdk in ('21','25')},
 limits=[
  'Actual old ecology command path (only package-private constructor seam added) reproduced3failures: queued reset deleted saved tank after permission withdrawal and after disconnect; dashboard sent all7lines after permission withdrawal on firstline. Negative source and rawXML retained.',
  'EcologyController now binds requests to PlayerCommandQueue connections and shared PlayerCommandAccess. Admission and immediately-before-work checks run on original player region; verify plugin/server, UUID, online/current player object,connection and ecology permission. Maximum5sec authorization wait,30sec start deadline; close cancels current wait before retiring queue and shutting down owned worker. Queued old-connection requests skip service; no persistent tank deleted on disconnect.',
  'Shared PlayerCommandAccess extracts existing radio access mechanism with a fixed permission list; RadioPlayerAccess retains radio/manage policy and public behavior through delegation. All26existing radio command authorization cases and full current communication tests rerun. No radio schema, tick, message/ack or archival behavior changed.',
  'Every reply line rechecks current region/context/permissions; duplicate or retired callbacks and send failure cannot replay service. IO errors logged server-side without exposing paths; expected user errors use512codepoint plain text. No durable request receipt: lack of response is not proof of failed commit. Already-entered service can commit after revocation/disconnect; storage-monitor test observes this boundary. No atomic permission/IO lease claimed.',
  '23new cases cover3negative scenarios plus real start/program/step/replay/reset, denial, reconnect/player replacement, server/online changes, wrong regions, scheduler/permission failures,timeout/deadline and late callbacks,commit/reply separation,close/directory release,128queued request saturation,IO failure/explicit retry,bounded malformed-input reply,and immutable argument capture. Strict player proxy fails on unauthorized thread or world/inventory APIs; real files and real worker used.',
  'First focused46case run had1testfixture failure: success path requested reproductionMass64 although current limit is32. Corrected fixture to32 and asserted intermediate success; production unchanged. Added3cases for rejected input/plain replies,post-entry permission withdrawal and argument copying. All initial/final source and reports retained.',
  'Final JDK21/25 independently compiled8modules with identical410inputs and each passed252cases/28classes,zero failures/errors/skips,retaining229prior cases. Serial in-process Maven192MiBheap/128MiBmetaspace/512KiBstack;3stable1000MiBphysical+commit/1024MiBdisk/nootherJava admission;0.25sec guard384MiBmemory/256MiBdisk/1200sec owned-tree only. Monitoring not reservation or absolute OOM guarantee.',
  'Targeted unit scope only; full prior1568/134matrix is historical and not proof for current410inputs. No full verify/package,candidate,server,Folia/Paper integration,realprovider,human acceptance,release orpush. No historicalcleanup/compression or otherprocess changes.'
 ])
save(out/'summary.json',summary)
manifest={p.relative_to(out).as_posix():dict(bytes=p.stat().st_size,sha256=sha(p)) for p in sorted(out.rglob('*')) if p.is_file()}
save(out/'manifest.json',manifest)
print(json.dumps(dict(files=len(manifest),newTests=23,relatedTestsPerJdk=252,originalReports=summary['originalReports'])))
