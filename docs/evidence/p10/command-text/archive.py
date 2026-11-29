from pathlib import Path
from datetime import datetime, timezone
from collections import Counter
import hashlib, json, shutil, subprocess, sys, xml.etree.ElementTree as ET, zipfile

root = Path(__file__).resolve().parents[2]; work = Path(__file__).resolve().parent
sys.path.insert(0, str(root / 'scripts'))
import build_release_candidate as builder
read = lambda p: json.loads(p.read_text(encoding='utf-8-sig'))
sha = lambda p: hashlib.sha256(p.read_bytes()).hexdigest()
base = read(work / 'base.json')['baseCommit']
assert subprocess.check_output(['git','rev-parse','HEAD'],cwd=root,text=True).strip() == base
inputs = builder.build_input_hashes(root, tuple(builder.PROFILES))
assert len(inputs) == 399
baseline = Counter(tuple(c) for c in read(work/'baseline.json')['cases'])
selection = set(read(work/'selection.json')['classes'])
assert len(selection) == 19 and sum(baseline.values()) == 324
all_cases = {}; originals = 0
for label in ('negative-21','final-21','final-25'):
    folder = work / label; r = read(folder / 'result.json')
    assert r['sourceUnchanged'] and r['dependenciesUnchanged'] and r['noJvmDiagnostics'] and not r['resourceGuard']['aborted']
    suites = [ET.parse(p).getroot() for p in sorted((folder/'reports').rglob('TEST-*.xml'))]
    totals = {k: sum(int(s.get(k,'0')) for s in suites) for k in ('tests','failures','errors','skipped')}
    assert totals == r['tests']; originals += len(suites)
    if label == 'negative-21':
        assert not r['passed'] and r['exitCode'] == 1 and totals == dict(tests=10,failures=9,errors=0,skipped=0)
    else:
        assert r['passed'] and r['exitCode'] == 0 and totals == dict(tests=334,failures=0,errors=0,skipped=0)
        assert {s.get('name') for s in suites} == selection
        current = Counter((c.get('classname'),c.get('name')) for s in suites for c in s.findall('testcase'))
        assert baseline <= current and sum((current-baseline).values()) == 10
        assert read(folder/'source-hashes.json') == inputs
        all_cases[label] = current
assert all_cases['final-21'] == all_cases['final-25'] and originals == 41
out = root / 'docs/evidence/p10/command-text'; out.mkdir(parents=True,exist_ok=False)
(out/'.gitattributes').write_text('* -text -whitespace\n')
for name in ('base.json','baseline.json','selection.json','run.py','run-before-native-admission.py','admission-helper-failure.json','wait_run.py','run_finals.py','dependencies.py','admission.jsonl','archive.py','verify.py'):
    shutil.copy2(work/name,out/name)
def zip_files(path, folder, names):
    with zipfile.ZipFile(path,'x',zipfile.ZIP_DEFLATED) as z:
        for name in names: z.write(folder/name,name)
for label in ('negative-21','final-21','final-25'):
    src=work/label; dst=out/label; dst.mkdir()
    for name in ('result.json','source-hashes.json','compiled-hashes.json','test-dependencies.json','provider-dependencies.json','maven.log'):
        shutil.copy2(src/name,dst/name)
    zip_files(dst/'source.zip',src/'source',read(src/'source-hashes.json'))
    zip_files(dst/'compiled.zip',src/'source',read(src/'compiled-hashes.json'))
    zip_files(dst/'reports.zip',src/'reports',[p.relative_to(src/'reports').as_posix() for p in sorted((src/'reports').rglob('TEST-*.xml'))])
changed = {}; parent = {}
tracked = set(subprocess.check_output(['git','ls-tree','-r','--name-only',base],cwd=root,text=True).splitlines())
for name,digest in inputs.items():
    if name not in tracked: changed[name]=digest; continue
    old=subprocess.check_output(['git','show',base+':'+name],cwd=root)
    if old.replace(b'\r\n',b'\n') != (root/name).read_bytes().replace(b'\r\n',b'\n'):
        changed[name]=digest; parent[name]=old
assert len(changed)==7
with zipfile.ZipFile(out/'parent-changed-source.zip','x',zipfile.ZIP_DEFLATED) as z:
    for name,data in parent.items():z.writestr(name,data)
for i,command in enumerate(([sys.executable,'scripts/check_boundaries.py'],['git','diff','--check'])):
    result=subprocess.run(command,cwd=root,stdout=subprocess.PIPE,stderr=subprocess.STDOUT)
    (out/f'check-{i}.log').write_bytes(result.stdout);assert result.returncode==0
summary=dict(baseCommit=base,recordedAt=datetime.now(timezone.utc).isoformat(),newTests=10,
    relatedTestsPerJdk=334,relatedClassesPerJdk=19,previousRelatedCasesPreserved=324,sourceInputs=399,
    defaultInputs=len(builder.build_input_hashes(root)),sourceSha256=changed,originalReports=41,
    compiledFilesPerJdk={jdk:len(read(work/f'final-{jdk}/compiled-hashes.json')) for jdk in ('21','25')},
    limits=[
        'Unmodified committed production first reproduced9 failures among10 new cases;the exact240UTF16 field control passed. Both finalJDKs independently compiled8 modules and passed334 related cases/19 classes with identical case identities,retaining324 previous related cases. Includes all117 optional bridge tests. This is focused validation,not a new full1437/130 baseline run or complete Maven verify/package lifecycle.',
        'Catalog responses and design command delivery/stored receipts share a plain text formatter:512Unicode-code-point limit including ellipsis,exact-limit lines retain their final character,isolated surrogate code units becomeU+FFFD,and controls/format/line separators become spaces. Recipe metadata keeps its240UTF16-unit prefix budget plus optional ellipsis and backs up before splitting a valid pair. Authorization,connection,bridge identity and sender-failure semantics remain under existing tests.',
        'Serial Maven in-process tests:192MiB heap,128MiBmetaspace,512KiBstacks;admission1000MiB physical+commit,nootherJava and1024MiBdisk. Owned-tree guard384MiBmemory/128MiBdisk/1200s. No other job modified,no deletion/compression.',
        'A final21 admission attempt could not spawn the PowerShell process probe under memory pressure;no testJVM or final source directory started. The runner now enumerates processes with native Win32Toolhelp instead of spawning PowerShell,with unchanged memory/disk thresholds and fail-closed probe errors. The old runner and failure record are retained.',
        'Cached real API artifact/POM bytes checked against locks and prior preparation;no upstream rebuild or upstream test rerun. Actual Bukkit interfaces and unit proxies,not server/visual/human acceptance. Python/Node production unchanged;their suites not rerun. No candidate,deployment,release or push.'
    ])
(out/'summary.json').write_text(json.dumps(summary,indent=2)+'\n')
manifest={p.relative_to(out).as_posix():dict(bytes=p.stat().st_size,sha256=sha(p)) for p in sorted(out.rglob('*')) if p.is_file()}
(out/'manifest.json').write_text(json.dumps(manifest,indent=2)+'\n')
print(json.dumps(dict(files=len(manifest),newTests=10,relatedTestsPerJdk=334,classes=19,originalReports=41)))
