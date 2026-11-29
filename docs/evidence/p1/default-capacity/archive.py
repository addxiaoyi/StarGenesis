from pathlib import Path
from datetime import datetime, timezone
from collections import Counter
import hashlib, json, shutil, subprocess, sys, xml.etree.ElementTree as ET, zipfile
sys.path.insert(0, str(Path(__file__).resolve().parent))
from measurements import read_measurements

root = Path(__file__).resolve().parents[2]
work = Path(__file__).resolve().parent
sys.path.insert(0, str(root / 'scripts'))
import build_release_candidate as builder
read = lambda p: json.loads(p.read_text(encoding='utf-8-sig'))
sha = lambda p: hashlib.sha256(p.read_bytes()).hexdigest()
base = read(work / 'base.json')['baseCommit']
assert subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=root, text=True).strip() == base
inputs = builder.build_input_hashes(root, tuple(builder.PROFILES))
parent_path = root / 'docs/evidence/p4/journal-byte-budget/final-21/source-hashes.json'
parent = read(parent_path)
test_path = 'stargenesis-paper/src/test/java/dev/stargenesis/paper/LabDefaultCapacityTest.java'
assert len(inputs) == 401 and len(parent) == 400
assert set(inputs) - set(parent) == {test_path} and all(inputs[n] == h for n, h in parent.items())
selection = set(read(work / 'selection.json')['classes'])
previous = Counter(tuple(c) for c in read(work / 'baseline.json')['cases'])
assert len(selection) == 4 and sum(previous.values()) == 39
all_cases = {}
for jdk in ('21', '25'):
    folder = work / ('final-' + jdk)
    r = read(folder / 'result.json')
    assert r['passed'] and r['exitCode'] == 0 and r['tests'] == dict(tests=138, failures=0, errors=0, skipped=0)
    assert r['sourceUnchanged'] and r['dependenciesUnchanged'] and r['noJvmDiagnostics'] and not r['resourceGuard']['aborted']
    assert read(folder / 'source-hashes.json') == inputs
    suites = [ET.parse(p).getroot() for p in sorted((folder / 'reports').rglob('TEST-*.xml'))]
    assert len(suites) == 4 and {s.get('name') for s in suites} == selection
    cases = Counter((c.get('classname'), c.get('name')) for s in suites for c in s.findall('testcase'))
    assert previous <= cases and sum((cases - previous).values()) == 99
    all_cases[jdk] = cases
assert all_cases['21'] == all_cases['25']
measurements = read_measurements(work / 'final-21/maven.log')
assert measurements == read_measurements(work / 'final-25/maven.log')
out = root / 'docs/evidence/p1/default-capacity'
out.mkdir(parents=True, exist_ok=False)
(out / '.gitattributes').write_text('* -text -whitespace\n')
for name in ('archive.py', 'verify.py', 'run.py', 'wait_run.py', 'run_finals.py', 'dependencies.py',
             'base.json', 'selection.json', 'baseline.json', 'admission.jsonl', 'measurements.py',
             'archive-before-import-path.py', 'archive-import-failure.json'):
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
(out / 'measurements.json').write_text(json.dumps(measurements, indent=2) + '\n')
summary = dict(baseCommit=base, recordedAt=datetime.now(timezone.utc).isoformat(), newTests=99,
    relatedTestsPerJdk=138, relatedClassesPerJdk=4, previousRelatedCasesPreserved=39,
    sourceInputs=401, defaultInputs=len(builder.build_input_hashes(root)), originalReports=8,
    addedSource={test_path: inputs[test_path]}, parentInputs=parent_path.relative_to(root).as_posix(),
    parentInputsSha256=sha(parent_path), productionChanged=False,
    compiledFilesPerJdk={jdk: len(read(work / f'final-{jdk}/compiled-hashes.json')) for jdk in ('21', '25')},
    scenariosPerJdk=99, checkpointsPerJdk=sum(r['checkpoints'] for r in measurements),
    maximumEvidenceBytes=max(r['maximumBytes'] for r in measurements),
    maximumEvidenceCase=max(measurements,key=lambda r:r['maximumBytes']),
    terminalReasons=dict(Counter(r['reason'] for r in measurements)),
    limits=[
        'Tests only:all400 previous build inputs byte-identical to4e7cbf0;one new class adds99 parameterized default-capacity cases. EachJDK independently compiled8modules and passed138 related cases/4classes,retaining39 previous cases. Focused validation,not full1549/132 inventory or Maven verify/package.',
        'Currentgenesis-sandbox/1 source uses seed only for3 wall openings and worldId to derive UUID-ordered agents;physical initial positions are otherwise fixed. The matrix covers3*(1!+2!+3!+4!)=99 initial terrain/order combinations at fixedSandboxConfig defaults. It uses40-character host world IDs and20-character seeds,empty host commands,initial/every100step/terminal atomic persistence and both real recovery readers. Fullreplay validation is performed by those readers. No pause or shortened run.',
        'The source-derived finite coverage applies only to current default new-run physics and fixed default host budgets. Custombudgets/configurations,imported/resumedhistories,filesystem crash durability,actual scheduler/server load and human acceptance are outside this evidence. Identity hashes differ by seed/world and are not claimed equal between scenarios.',
        'SerialMaven in-process tests:192MiBheap,128MiBmetaspace,512KiBstacks;admission1000MiBphysical+commit,nootherJava,1024MiBdisk. Owned-tree guard384MiBmemory/128MiBdisk/1200s. One experiment/evidence file percase. Nootherjobmodified,no historical directory deletion/compression.',
        'No production source change or old-code failure claim. CachedAPI dependency bytes checked,upstream not rebuilt. No fullsuite,candidate,server,provider,human acceptance,release orpush. Earlier full1437/130 and later334/19command-text and160/18radio focused results retain their ownsource identities.'
    ])
(out / 'summary.json').write_text(json.dumps(summary, indent=2) + '\n')
manifest = {p.relative_to(out).as_posix(): dict(bytes=p.stat().st_size, sha256=sha(p))
            for p in sorted(out.rglob('*')) if p.is_file()}
(out / 'manifest.json').write_text(json.dumps(manifest, indent=2) + '\n')
print(json.dumps(dict(files=len(manifest), newTests=99, relatedTestsPerJdk=138, classes=4, originalReports=8)))
