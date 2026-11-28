from pathlib import Path
from datetime import datetime,timezone
import hashlib,json,shutil,subprocess,sys,zipfile

root=Path(__file__).resolve().parents[2];work=Path(__file__).resolve().parent
sys.path.insert(0,str(root/'scripts'))
import build_release_candidate as builder
read=lambda p:json.loads(p.read_text(encoding='utf-8-sig'))
sha=lambda p:hashlib.sha256(p.read_bytes()).hexdigest()
inputs=builder.build_input_hashes(root,tuple(builder.PROFILES))
matrix=read(work/'matrix.json');base=read(work/'base.json')['baseCommit']
assert matrix['passed'] and len(inputs)==398
assert len(builder.build_input_hashes(root))==367
assert subprocess.check_output(['git','rev-parse','HEAD'],cwd=root,text=True).strip()==base
assert all(read(work/f'final-{jdk}/source-hashes.json')==inputs for jdk in ('21','25'))
out=root/'docs/evidence/p10/catalog-command-access';out.mkdir(parents=True,exist_ok=False)
(out/'.gitattributes').write_text('* -text -whitespace\n')
for name in ('base.json','baseline.json','matrix.json','inventory.json','runtime-21.json','runtime-25.json',
             'run.py','run_final.py','wait_final.py','capture_all.py','direct.py','matrix.py','resume_matrix.py','archive.py','verify.py',
             'dependencies.py','admission.jsonl','direct-admission.jsonl','direct-initial.py','direct-disk-retry.py','interrupted-gameplay.json',
             'record_memory_abort.py','interrupted-operations.json','matrix-before-operations-retry.py',
             'direct-before-split.py','matrix-before-split.py','matrix-split-initial.py','direct-small.py','split-batches.json'):
    shutil.copy2(work/name,out/name)
shutil.copy2(root/'.work/trust-history/core-runtime.json',out/'historical-core-runtime.json')
shutil.copy2(root/'.work/trust-history/junit-console-download.json',out/'junit-console-download.json')
def zip_files(destination,folder,names):
    with zipfile.ZipFile(destination,'x',zipfile.ZIP_DEFLATED) as z:
        for name in names:z.write(folder/name,name)
labels=['negative-21','java21-gameplay','java25-operations',*[row['label'] for row in matrix['batches']]]
assert len(labels)==len(set(labels))==17
raw_reports=0
for label in labels:
    src=work/label;dst=out/label;dst.mkdir();r=read(src/'result.json')
    for name in ('result.json','source-hashes.json'):
        shutil.copy2(src/name,dst/name)
    if label in ('java21-gameplay','java25-operations'):
        shutil.copy2(src/'junit.log',dst/'junit.log')
        assert r['resourceGuard']['aborted'] and r['exitCode']==1 and not list((src/'raw-reports').glob('TEST-*.xml'))
        continue
    if label.startswith(('negative-','final-')):
        for name in ('provider-dependencies.json','test-dependencies.json','compiled-hashes.json','maven.log'):
            shutil.copy2(src/name,dst/name)
        zip_files(dst/'source.zip',src/'source',read(src/'source-hashes.json'))
        zip_files(dst/'compiled.zip',src/'source',read(src/'compiled-hashes.json'))
        raw_reports+=r['reports']
    else:
        shutil.copy2(src/'junit.log',dst/'junit.log')
        zip_files(dst/'raw-reports.zip',src/'raw-reports',[p.name for p in sorted((src/'raw-reports').glob('TEST-*.xml'))])
        raw_reports+=r['rawReports']
    zip_files(dst/'reports.zip',src/'reports',[p.relative_to(src/'reports').as_posix() for p in sorted((src/'reports').rglob('TEST-*.xml'))])
assert raw_reports==47
changed={};parent={}
tracked=set(subprocess.check_output(['git','ls-tree','-r','--name-only',base],cwd=root,text=True).splitlines())
for name,digest in inputs.items():
    if name not in tracked:changed[name]=digest;continue
    original=subprocess.check_output(['git','show',base+':'+name],cwd=root)
    if original.replace(b'\r\n',b'\n')!=(root/name).read_bytes().replace(b'\r\n',b'\n'):
        changed[name]=digest;parent[name]=original
assert len(changed)==9
with zipfile.ZipFile(out/'parent-changed-source.zip','x',zipfile.ZIP_DEFLATED) as z:
    for name,data in parent.items():z.writestr(name,data)
checks=[]
for i,cmd in enumerate(([sys.executable,'scripts/check_boundaries.py'],['git','diff','--check'])):
    result=subprocess.run(cmd,cwd=root,stdout=subprocess.PIPE,stderr=subprocess.STDOUT)
    (out/f'check-{i}.log').write_bytes(result.stdout);assert result.returncode==0
    checks.append(dict(command=cmd,exitCode=result.returncode))
summary=dict(baseCommit=base,recordedAt=datetime.now(timezone.utc).isoformat(),newTests=48,
    relatedTestsPerJdk=221,relatedClassesPerJdk=16,testsPerJdk=1437,classesPerJdk=130,
    defaultTestsPerJdk=1320,optionalTestsPerJdk=117,sourceInputs=398,defaultInputs=367,
    sourceSha256=changed,originalReports=raw_reports,classReports=263,
    compiledFilesPerJdk={jdk:len(read(work/f'runtime-{jdk}.json')['compiledOutputs']) for jdk in ('21','25')},
    checks=checks,previousCasesPreserved=1389,
    interruptedAttempt='java21-gameplay: owned process tree stopped when available disk dropped below128MiB;sampled minimum24MiB,exit1,no completeXML. Subsequent inspection found only102297 bytes in its owned directory;disk-use cause not established. Remaining direct-batch disk admission raised to1024MiB. java25-operations: stopped its own process tree when physical memory reached382MiB against384MiB guard;commit453MiB,disk4266MiB,exit1,no completeXML. Source,compiled outputs and dependencies rechecked unchanged. Both original result/log/source hashes retained. Java21 retry uses a new directory;Java25 operations split into five smaller serial groups,all using identical compiled inputs. No incomplete attempt is counted as test success/failure. Initial split dispatcher had a Python variable collision and exited before starting a test JVM;its source is retained and the loop variable corrected.',
    limits=[
        'Unmodified committed production first reproduced six new permission regressions;only three existing test files differed. Both final JDKs independently compiled all eight modules and passed221 related cases/16 classes. Four bounded directJUnit batches onJDK21 and eight onJDK25 then ran1216 remaining cases from those exact compiled outputs. The interruptedJDK25 operations group is covered by five smaller serial groups. Full current1437 cases/130 classes match acrossJDKs and preserve1389 previous identities. This is complete unit coverage,not full Maven verify/package lifecycle or candidate/server acceptance.',
        'Host wiring supplies the plugin lifecycle. Player commands require the original current connection and owning region before/after every service operation and before each reply;permission/context failure is terminal for that query. Offline constructors omit plugin ownership but still enforce player connection/region and permission. Non-player dispatch is synchronous;actual provider thread restrictions remain provider-owned.',
        'Held-item queries pin the ItemStackBridge registration and check authorization around lookup,inventory/stack access,capture and final registration validation. No inventory writes or asset delivery. Sender/output exceptions cannot restart delivery. Model/item IDs are validated before lookup;each reply is plain text capped at512 code points. Checks are observations,not atomic revocation leases or rollback of already-started callbacks.',
        'Maven192MiB heap/128MiB metaspace;directJUnit160MiB/96MiB.512KiB stacks and serial owned batches. Maven requires1000MiB physical+commit/no otherJava. Initial direct admission900MiB/no otherJava;after repeated contention,a future-only policy also accepts exactlyone measured<=128MiBheap/<=320MiBworkingSet/SerialGC/<=2CPU Java process if available physical+commit remain>=1100MiB for3 consecutive samples. ZerootherJava still requires900MiB for3 samples. Initial disk256MiB raised to1024MiB after interruption;later memory guard raised256to384MiB. Own-tree guard also enforces128MiBdisk/1200s. Earlier runners/admission/results preserved;other jobs untouched.',
        'After theJDK25 operations interruption and prolonged admission waits,only its remaining39classes/574tests use five splitJVMs with96MiBheap/80MiBmetaspace/16MiBcodecache/1CPU,88MiB less plannedJava-region maxima. Three stable samples still required:zerootherJava900MiB;one measuredsmallJava1000MiB;disk1024MiB. Runtime384MiBmemory/128MiBdisk guards unchanged. No tests/compiledinputs changed. Earlier runners and resource records preserved.',
        'Actual Bukkit interfaces,registered services and strict unit proxies;no real scheduler,inventory/server or visual acceptance. API dependencies verified against locks but upstream sources/tests not rebuilt. Python/Node production unchanged;their suites not rerun. No deployment,operator keys,candidate,release,push or deletion/compression in this batch.'
    ])
(out/'summary.json').write_text(json.dumps(summary,indent=2)+'\n')
manifest={p.relative_to(out).as_posix():dict(bytes=p.stat().st_size,sha256=sha(p)) for p in sorted(out.rglob('*')) if p.is_file()}
(out/'manifest.json').write_text(json.dumps(manifest,indent=2)+'\n')
print(json.dumps(dict(files=len(manifest),testsPerJdk=1437,classes=130,originalReports=47)))
