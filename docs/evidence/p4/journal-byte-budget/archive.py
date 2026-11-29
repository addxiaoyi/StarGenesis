from pathlib import Path
from datetime import datetime, timezone
from collections import Counter
import hashlib, json, shutil, subprocess, sys, xml.etree.ElementTree as ET, zipfile

root = Path(__file__).resolve().parents[2]
work = Path(__file__).resolve().parent
sys.path.insert(0, str(root / 'scripts'))
import build_release_candidate as builder
read = lambda p: json.loads(p.read_text(encoding='utf-8-sig'))
sha = lambda p: hashlib.sha256(p.read_bytes()).hexdigest()
base = read(work / 'base.json')['baseCommit']
assert subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=root, text=True).strip() == base
inputs = builder.build_input_hashes(root, tuple(builder.PROFILES))
parent_path = root / 'docs/evidence/p10/command-text/final-21/source-hashes.json'
parent = read(parent_path)
test_path = 'stargenesis-paper/src/test/java/dev/stargenesis/paper/communication/RadioJournalCapacityTest.java'
assert len(inputs) == 400 and len(parent) == 399
assert set(inputs) - set(parent) == {test_path} and all(inputs[n] == h for n, h in parent.items())
selection = set(read(work / 'selection.json')['classes'])
previous = Counter(tuple(c) for c in read(work / 'baseline.json')['cases'])
assert len(selection) == 18 and sum(previous.values()) == 157
all_cases = {}
for jdk in ('21', '25'):
    folder = work / ('final-' + jdk)
    r = read(folder / 'result.json')
    assert r['passed'] and r['exitCode'] == 0 and r['tests'] == dict(tests=160, failures=0, errors=0, skipped=0)
    assert r['sourceUnchanged'] and r['dependenciesUnchanged'] and r['noJvmDiagnostics'] and not r['resourceGuard']['aborted']
    assert read(folder / 'source-hashes.json') == inputs
    suites = [ET.parse(p).getroot() for p in sorted((folder / 'reports').rglob('TEST-*.xml'))]
    assert len(suites) == 18 and {s.get('name') for s in suites} == selection
    cases = Counter((c.get('classname'), c.get('name')) for s in suites for c in s.findall('testcase'))
    assert previous <= cases and sum((cases - previous).values()) == 3
    all_cases[jdk] = cases
assert all_cases['21'] == all_cases['25']
out = root / 'docs/evidence/p4/journal-byte-budget'
out.mkdir(parents=True, exist_ok=False)
(out / '.gitattributes').write_text('* -text -whitespace\n')
for name in ('archive.py', 'verify.py', 'run.py', 'wait_run.py', 'run_finals.py', 'dependencies.py',
             'base.json', 'selection.json', 'baseline.json', 'admission.jsonl'):
    shutil.copy2(work / name, out / name)
def zip_files(path, folder, names):
    with zipfile.ZipFile(path, 'x', zipfile.ZIP_DEFLATED) as z:
        for name in names: z.write(folder / name, name)
for jdk in ('21', '25'):
    src = work / ('final-' + jdk)
    dst = out / ('final-' + jdk)
    dst.mkdir()
    for name in ('result.json', 'source-hashes.json', 'compiled-hashes.json', 'test-dependencies.json',
                 'provider-dependencies.json', 'maven.log'):
        shutil.copy2(src / name, dst / name)
    zip_files(dst / 'source.zip', src / 'source', inputs)
    zip_files(dst / 'compiled.zip', src / 'source', read(src / 'compiled-hashes.json'))
    zip_files(dst / 'reports.zip', src / 'reports',
              [p.relative_to(src / 'reports').as_posix() for p in sorted((src / 'reports').rglob('TEST-*.xml'))])
for index, command in enumerate(([sys.executable, 'scripts/check_boundaries.py'], ['git', 'diff', '--check'])):
    result = subprocess.run(command, cwd=root, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    (out / f'check-{index}.log').write_bytes(result.stdout)
    assert result.returncode == 0
summary = dict(baseCommit=base, recordedAt=datetime.now(timezone.utc).isoformat(), newTests=3,
    relatedTestsPerJdk=160, relatedClassesPerJdk=18, previousRelatedCasesPreserved=157,
    sourceInputs=400, defaultInputs=len(builder.build_input_hashes(root)), originalReports=36,
    addedSource={test_path: inputs[test_path]}, parentInputs=parent_path.relative_to(root).as_posix(),
    parentInputsSha256=sha(parent_path), productionChanged=False,
    compiledFilesPerJdk={jdk: len(read(work / f'final-{jdk}/compiled-hashes.json')) for jdk in ('21', '25')},
    limits=[
        'Tests only: all399 previous build inputs byte-identical to the command-text commit;one new test class adds3 cases. EachJDK independently compiled8 modules and passed160 communication cases/18 classes with identical identities,retaining157 previous cases. Focused validation,not full1450/131 inventory or Maven verify/package.',
        'Valid acknowledged message histories are padded with legal trailingJSON whitespace to exercise actual byte limits. Six16MiB committed archives use the96MiB archive reservation;active writes,recovery and old-identity deduplication continue while another rotation rejects without changing the committed bytes or dirty clock. Five16MiB archives plus one16MiB unreferenced preparation can recover and replace only that slot. A one-byte orphan beyond96MiB rejects recovery/save and preserves committed history.',
        'Fixture writes and hashes use8KiB buffers;at most96MiB plus one byte of archives per case,ordinary active state and staging separately. These deterministic bounds are not a realistic density,capacity-throughput benchmark or production performance result.',
        'Serial Maven in-process tests:192MiB heap,128MiBmetaspace,512KiBstacks;admission1000MiB physical+commit,nootherJava and1024MiBdisk. Owned-tree guard384MiBmemory/128MiBdisk/1200s. No other job modified,no historical directory deletion/compression.',
        'No production source change or old-code failure claim. CachedAPI dependency bytes checked,upstream not rebuilt. No server,provider,human acceptance,candidate,release or push. Prior full1437/130 remains evidence for98304ab;the latest334/19 command-text regression is separately archived.'
    ])
(out / 'summary.json').write_text(json.dumps(summary, indent=2) + '\n')
manifest = {p.relative_to(out).as_posix(): dict(bytes=p.stat().st_size, sha256=sha(p))
            for p in sorted(out.rglob('*')) if p.is_file()}
(out / 'manifest.json').write_text(json.dumps(manifest, indent=2) + '\n')
print(json.dumps(dict(files=len(manifest), newTests=3, relatedTestsPerJdk=160, classes=18, originalReports=36)))
