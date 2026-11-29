from pathlib import Path
from datetime import datetime, timezone
import hashlib, json, shutil, subprocess, sys, zipfile

root = Path(__file__).resolve().parents[2]
work = Path(__file__).resolve().parent
sys.path.insert(0, str(root/'scripts'))
import build_release_candidate as builder
read = lambda p: json.loads(p.read_text(encoding='utf-8-sig'))
sha = lambda p: hashlib.sha256(p.read_bytes()).hexdigest()
save = lambda p,v: p.write_text(json.dumps(v, indent=2)+'\n', encoding='utf-8')
base = read(work/'base.json')
assert subprocess.check_output(['git','rev-parse','HEAD'], cwd=root, text=True).strip() == base['commit']
inputs = builder.build_input_hashes(root, tuple(builder.PROFILES))
selection = read(work/'related.json'); assert inputs == selection['sourceHashes'] and len(inputs) == 408
finals = {'21':'java21-current', '25':'java25-current'}
failed = {'java25-final', 'java25-fresh-compiler'}
labels = ('java21-initial', 'java21-final', 'java25-final', 'java25-fresh-compiler', 'java25-current', 'java21-current')
results = {label: read(work/label/'result.json') for label in labels}
for label, result in results.items():
    assert not result['resourceGuard']['aborted']
    assert result['sourceUnchanged'] and result['dependenciesUnchanged'] and result['noJvmDiagnostics']
    assert result['passed'] == (label not in failed) and result['exitCode'] == (1 if label in failed else 0)
    if label in finals.values(): assert read(work/label/'source-hashes.json') == inputs
assert results[finals['21']]['cases'] == results[finals['25']]['cases'] == selection['cases']
for label in failed:
    assert results[label]['tests'] == dict(tests=75,failures=0,errors=0,skipped=0)
    assert b'com.sun.tools.javac.util.UnsharedNameTable' in (work/label/'maven.log').read_bytes()
out = root/'docs/evidence/p11/editor-command-flows'
out.mkdir(parents=True, exist_ok=False)
(out/'.gitattributes').write_text('* -text -whitespace\n')
for name in ('archive.py','verify.py','run.py','prepare.py','base.json','baseline.json','focused.json','related.json','build-admission.jsonl'):
    shutil.copy2(work/name, out/name)
for src, name in ((root/'.work/rc6-build/safety.py', 'safety.py'),
                  (root/'.work/factory-storage-admission/dependencies.py', 'dependencies.py')):
    shutil.copy2(src, out/name)

def zip_files(path, folder, names):
    with zipfile.ZipFile(path, 'x', zipfile.ZIP_DEFLATED) as z:
        for name in names: z.write(folder/name, name)

zip_files(out/'before-source.zip', work/'before', base['sourceHashes'])
save(out/'source-hashes.json', inputs)
changed = [
    'stargenesis-paper/src/main/java/dev/stargenesis/paper/blueprint/BlueprintController.java',
    'stargenesis-paper/src/main/java/dev/stargenesis/paper/program/ProgramController.java',
    'stargenesis-paper/src/test/java/dev/stargenesis/paper/blueprint/BlueprintControllerTest.java',
    'stargenesis-paper/src/test/java/dev/stargenesis/paper/program/ProgramControllerTest.java',
    'stargenesis-paper/src/test/java/dev/stargenesis/paper/runtime/EditorCommandPlayer.java',
]
for label in labels:
    src, dst = work/label, out/label
    dst.mkdir()
    for name in ('result.json','selection.json','source-hashes.json','compiled-hashes.json','test-dependencies.json','provider-dependencies.json','maven.log'):
        shutil.copy2(src/name, dst/name)
    zip_files(dst/'source.zip', src/'source', read(src/'source-hashes.json'))
    zip_files(dst/'compiled.zip', src/'source', read(src/'compiled-hashes.json'))
    zip_files(dst/'reports.zip', src/'reports', sorted(p.relative_to(src/'reports').as_posix() for p in (src/'reports').rglob('TEST-*.xml')))
dependency_evidence = root/'docs/evidence/p11/unit-refresh-20261129/runtime-21.json'
known = read(dependency_evidence)['dependencySha256']
for label in labels:
    current = read(work/label/'test-dependencies.json')
    assert current and all(known.get(p) == h == sha(Path(p)) for p,h in current.items())
save(out/'dependency-baseline.json', dict(evidence=dependency_evidence.relative_to(root).as_posix(), sha256=sha(dependency_evidence)))
plugin = Path('C:/Users/Administrator/.m2/repository/org/apache/maven/plugins/maven-compiler-plugin/3.14.0/maven-compiler-plugin-3.14.0.jar')
with zipfile.ZipFile(plugin) as z:
    metadata = z.read('META-INF/maven/plugin.xml')
    assert b'${maven.compiler.compilerReuseStrategy}' in metadata and b'alwaysNew' in metadata
    (out/'compiler-plugin.xml').write_bytes(metadata)
save(out/'compiler-retry.json', dict(plugin=str(plugin),sha256=sha(plugin),failed=sorted(failed),retry=finals['25'],
    option='-Dmaven.compiler.compilerReuseStrategy=alwaysNew',
    observation='Two JDK25 in-process compiler attempts failed in UnsharedNameTable hashes=null while formatting diagnostics after75 design tests passed. Documented alwaysNew strategy did not resolve this. Both tests then used current three-argument PlayerQuitEvent with DISCONNECTED reason instead of the deprecated-for-removal two-argument overload. Final default-strategy JDK25 passed with identical production bytes and memory limits. No definitive toolchain root cause claimed.'))
checks = []
for index, command in enumerate(([sys.executable, 'scripts/check_boundaries.py'], ['git','diff','--check'])):
    check = subprocess.run(command, cwd=root, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    (out/f'check-{index}.log').write_bytes(check.stdout)
    checks.append(dict(command=command, exitCode=check.returncode))
    assert check.returncode == 0
save(out/'checks.json', checks)
summary = dict(baseCommit=base['commit'], recordedAt=datetime.now(timezone.utc).isoformat(),
    newTests=30, blueprintTests=14, programTests=16, relatedTestsPerJdk=216, relatedClassesPerJdk=21,
    previousRelatedCasesPreserved=186, sourceInputs=len(inputs), originalReports=sum(r['reports'] for r in results.values()),
    changedSources={name:inputs[name] for name in changed},
    finalLabels=finals,
    compiledFilesPerJdk={jdk:len(read(work/label/'compiled-hashes.json')) for jdk,label in finals.items()},
    dependencyJarsPerJdk={jdk:len(read(work/label/'test-dependencies.json')) for jdk,label in finals.items()},
    limits=[
        'Package-private constructors permit real BlueprintController/ProgramController command dispatch with actual sessions, interpreters and atomic document stores. Public plugin constructors still register the same listeners. No confirmed runtime defect or persistence/command behavior change in this batch.',
        'Strict Player proxy only permits UUID, exact permission checks and string replies. All new command cases fail on world/inventory/server access. Covers typed parsing, author/collaborator/read-only isolation, clone provenance, persisted permission revocation, dirty close/undo/discard, injected write failure/retry, separate-store CAS conflict, quit/shutdown, pagination, breakpoints and host budget across step/continue, context parsing/isolation/invalidation, and 1/20-tick replay.',
        'Initial JDK21 focused30/2 and first related216/21 passed. Test-only cleanup removed an unused import and renamed a test from stored bytes to stored program to match document equality assertion. Later both quit-event fixtures use current three-argument API with DISCONNECTED reason. All exact source snapshots retained; no production change between any runs.',
        'Two JDK25 attempts passed75design cases each then failed formatting diagnostics during paper test compilation with javac UnsharedNameTable hashes=null. Guard not triggered; documented compilerReuseStrategy=alwaysNew did not fix it. Final tests replace the deprecated-for-removal PlayerQuitEvent overload with current three-argument API; default compiler strategy then passes. Same192MiBheap/128MiBmetaspace throughout; all failed sources, partial outputs, reports and traces retained. No claim of definitive toolchain root cause or permanent fix.',
        'Final JDK21 and25 independently compile all eight modules at release21, then execute the same216 selected cases/21classes (186previous +30new), zero failures/errors/skips. Other classes are compiled but not run. Last full1568/134matrix is historical and not proof for these new408inputs; no full Maven verify/package, candidate, server, provider, human acceptance, release or push.',
        'Serial Maven in-process192MiBheap/128MiBmetaspace/512KiBstack, SerialGC,2CPU. Admission requires3stable samples with1000MiBphysical+commit,1024MiBdisk,zerootherJava. Guard polls0.25sec and stops only its child tree below384MiBmemory,256MiBdisk or1200sec. Guard is monitoring, not reservation or an absolute OOM guarantee.',
        'All source/compiled snapshots, original75Surefire XML, Maven logs, case baseline and dependency hashes are archived. Cached dependency identities checked against prior locked runtime; no upstream rebuild. No other process changed and no historical deletion/compression.'
    ])
save(out/'summary.json', summary)
manifest = {p.relative_to(out).as_posix():dict(bytes=p.stat().st_size,sha256=sha(p)) for p in sorted(out.rglob('*')) if p.is_file()}
save(out/'manifest.json', manifest)
print(json.dumps(dict(files=len(manifest),newTests=30,relatedTestsPerJdk=216,originalReports=summary['originalReports'])))
