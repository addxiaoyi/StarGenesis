from pathlib import Path
from datetime import datetime,timezone
import hashlib,json,shutil,subprocess,sys,zipfile
r=Path(__file__).resolve().parents[2];w=Path(__file__).resolve().parent
sys.path[:0]=[str(w),str(r/'scripts')];import build_release_candidate as b
from provenance import check_root_extraction
read=lambda p:json.loads(p.read_text(encoding='utf-8-sig'))
sha=lambda p:hashlib.sha256(p.read_bytes()).hexdigest()
save=lambda p,v:p.write_text(json.dumps(v,indent=2)+'\n',encoding='utf-8')
labels=['negative-21','negative-21-retry','negative-21-final','focused-21','shutdown-negative-21',
        'expanded-21','expanded-fixed-21','final-21','final-25']
expected=[(0,0),(0,0),(13,13),(13,0),(4,4),(107,1),(108,0),(701,0),(701,0)]
base=read(w/'base.json');inputs=b.build_input_hashes(r,tuple(b.PROFILES));baseline=read(w/'baseline.json')
assert subprocess.check_output(['git','rev-parse','HEAD'],cwd=r,text=True).strip()==base['commit']
assert inputs==read(w/'related.json')['sourceHashes'] and len(inputs)==423
for label,(tests,failures) in zip(labels,expected):
 result=read(w/label/'result.json')
 assert result['tests']==dict(tests=tests,failures=failures,errors=0,skipped=0),label
 assert result['passed']==bool(tests and not failures)
 assert result['exitCode']==(0 if result['passed'] else 1)
 assert all(result[k] for k in ('sourceUnchanged','dependenciesUnchanged','consistentReports','noJvmDiagnostics'))
 assert not result['resourceGuard']['aborted']
 if tests:assert result['exactCaseInventory'] and result['exactClassInventory']
 if label.startswith('final'):assert read(w/label/'source-hashes.json')==inputs
assert read(w/'final-21/result.json')['cases']==read(w/'final-25/result.json')['cases']
out=r/'docs/evidence/p11/plugin-entrypoint';out.mkdir(parents=True,exist_ok=False)
(out/'.gitattributes').write_text('* -text -whitespace\n')
for name in ('archive.py','verify.py','provenance.py','run.py','prepare.py','base.json','baseline.json','related.json','build-admission.jsonl'):
 shutil.copy2(w/name,out/name)
for src,name in ((r/'.work/rc6-build/safety.py','safety.py'),(r/'.work/factory-storage-admission/dependencies.py','dependencies.py')):
 shutil.copy2(src,out/name)
def archive(path,folder,names):
 with zipfile.ZipFile(path,'x',zipfile.ZIP_DEFLATED) as z:
  for name in names:z.write(folder/name,name)
with zipfile.ZipFile(out/'before-source.zip','x',zipfile.ZIP_DEFLATED) as z:
 for name in base['sourceHashes']:z.write(w/'before'/Path(name).name,name)
save(out/'source-hashes.json',inputs)
for label in labels:
 src,dst=w/label,out/label;dst.mkdir()
 for name in ('result.json','selection.json','source-hashes.json','compiled-hashes.json','test-dependencies.json','provider-dependencies.json','maven.log'):
  shutil.copy2(src/name,dst/name)
 archive(dst/'source.zip',src/'source',read(src/'source-hashes.json'))
 archive(dst/'compiled.zip',src/'source',read(src/'compiled-hashes.json'))
 archive(dst/'reports.zip',src/'reports',sorted(p.relative_to(src/'reports').as_posix() for p in (src/'reports').rglob('TEST-*.xml')))
dep=r/'docs/evidence/p11/unit-closure-20261129/runtime-21.json';known=read(dep)['dependencySha256']
for label in labels:
 dependencies=read(w/label/'test-dependencies.json')
 assert all(known.get(p)==h==sha(Path(p)) for p,h in dependencies.items())
save(out/'dependency-baseline.json',dict(evidence=dep.relative_to(r).as_posix(),sha256=sha(dep)))
provenance=check_root_extraction((w/'before/StarGenesisPlugin.java').read_text(encoding='utf-8'),
  (w/'negative-21-final/source/stargenesis-paper/src/main/java/dev/stargenesis/paper/GenesisCommands.java').read_text(encoding='utf-8'))
provenance['shutdown']='Shared shutdown extraction preserves unguarded provider lookups and unregister before later owned cleanup. Four direct tests fail and real worker locks remain until fixture finally cleanup. Not an instantiated JavaPlugin-loader negative test.'
save(out/'provenance.json',provenance)
checks=[]
for i,cmd in enumerate(([sys.executable,'scripts/check_boundaries.py'],['git','diff','--check'])):
 check=subprocess.run(cmd,cwd=r,stdout=subprocess.PIPE,stderr=subprocess.STDOUT)
 (out/f'check-{i}.log').write_bytes(check.stdout);assert check.returncode==0
 checks.append(dict(command=cmd,exitCode=check.returncode))
save(out/'checks.json',checks)
changed=[n for n in inputs if n not in read(r/'docs/evidence/p11/unit-closure-20261129/source-hashes.json')
 or inputs[n]!=read(r/'docs/evidence/p11/unit-closure-20261129/source-hashes.json')[n]]
summary=dict(baseCommit=base['commit'],recordedAt=datetime.now(timezone.utc).isoformat(),newTests=85,oldLogicFailures=17,
 relatedTestsPerJdk=701,relatedClassesPerJdk=35,previousCasesPreserved=616,sourceInputs=423,
 originalReports=sum(read(w/label/'result.json')['reports'] for label in labels),
 changedSources={n:inputs[n] for n in changed},
 compiledFilesPerJdk={jdk:len(read(w/f'final-{jdk}/compiled-hashes.json')) for jdk in ('21','25')},
 dependencyJarsPerJdk={jdk:len(read(w/f'final-{jdk}/test-dependencies.json')) for jdk in ('21','25')},
 finalResults={jdk:read(w/f'final-{jdk}/result.json')['tests'] for jdk in ('21','25')},
 fullMatrixRerun=False,expectedAllProfileTests=1809+85,expectedAllProfileClasses=144,acceptance='deferred',push=False,
 limits=[
  'Direct tests call the shared root executor/completer and shutdown/startup-rejection orchestration wired by StarGenesisPlugin. Headless Plugin/Player/Server/scheduler/provider proxies; no real JavaPlugin loader, listener registration dispatch, Paper/Folia lifecycle thread or client was run.',
  'Original root execute/completion bodies exactly match the negative extraction after enumerated field-to-Host delegate substitutions.13 failures reproduce reply/context/completion defects. Shutdown negative extraction retains original unguarded lookup/unregister ordering;four failures with real PersistentWorker directory locks. No assertion that unrelated full plugin initialization was executed.',
  'The first two negative attempts fail test compilation (ambiguous method reference,uninitialized final fixture field) and execute0 tests. Root focused13 passes. Expanded107 has1 failure: permission service exception wrongly sends a denial. Fixed108 passes. Final85 added cases include review permission and scheduler-return races;all intermediate inputs and XML are retained.',
  'Root uses original server/Player/UUID and owning-region,plugin-enabled and closed checks;help/status/debug check each read/reply. Permission exceptions and delivery failure stop output;messages are bounded plain512codepoints. Optional permission denial does not invalidate an otherwise authorized invocation.',
  'Completion filters authorized top-level/player-only routes,management/reviewer actions,safe256-character tokens and128 results. Publisher-only design discovery and recipe family compatibility are covered. Radio chip/fields/ack IDs come from selected verified definitions;ack protocol appears after sender/tick/sequence. Delegated controller syntax and execution validation remain authoritative.',
  'Player names are cached only on each target entity region;completion checks original current identities and viewer visibility without reading other player names.1024 cached entries and1024 pending startup captures bound memory. Null/throwing/retired/duplicate/late callbacks are inert;close cancels captures and retains failed handles for retry. Over-capacity names may be absent from suggestions;typed commands still perform actual validation.',
  'Shutdown closes root admission first and guards entire owned/provider lookup-close/unregister steps,aggregating failure while continuing. Incomplete owned references remain retryable. Startup RuntimeException/IOException/LinkageError triggers shared rollback before platform disable;logging/disable failure cannot bypass other cleanup. Fatal JVM errors are not swallowed.',
  'Authorization and identity checks are snapshots,not an atomic lease across delegate IO/worker entry. Work already entered may finish after revocation or shutdown;existing controllers own their runtime policy. Startup/close shared helper tests are not real platform acceptance.',
  'Each JDK independently compiles8modules from423identical inputs and runs701related cases/35classes,retaining616 prior identities and adding85. Last full1809/141matrix belongs to416 earlier inputs;1894/144 is an expectation only. Python/Node production and unit files are unchanged;their historical112/10 results were not rerun.',
  'Maven192MiBheap/128MiBmetaspace/512KiBstack/2CPU,serialGC. Three stable1000MiBphysical+commit/1024MiBdisk/nootherJVM admission samples;owned-process runtime guard384MiBmemory/256MiBdisk/1200seconds. No resource guard aborted. This is not resource reservation or proof against every OOM.',
  'No full Maven verify/package,candidate refresh,server/provider/player/production/formal-signature acceptance,push or deletion of old evidence. Actual acceptance deferred by user. All-stage completion remains unproven.'
 ])
save(out/'summary.json',summary)
save(out/'manifest.json',{p.relative_to(out).as_posix():dict(bytes=p.stat().st_size,sha256=sha(p)) for p in sorted(out.rglob('*')) if p.is_file()})
print(json.dumps({k:summary[k] for k in ('newTests','relatedTestsPerJdk','originalReports','compiledFilesPerJdk','dependencyJarsPerJdk')}))
