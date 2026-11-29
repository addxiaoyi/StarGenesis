from pathlib import Path
from datetime import datetime, timezone
from collections import Counter
import hashlib, json, shutil, subprocess, sys, xml.etree.ElementTree as ET, zipfile
sys.dont_write_bytecode = True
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
assert len(inputs) == 403
selection = set(read(work / 'selection.json')['classes'])
previous = Counter(tuple(c) for c in read(work / 'baseline.json')['cases'])
assert len(selection) == 6 and sum(previous.values()) == 139
all_cases = {}
for label in ('negative-21', 'focused-21', 'final-21', 'final-25'):
    folder = work / label
    result = read(folder / 'result.json')
    assert result['sourceUnchanged'] and result['dependenciesUnchanged'] and result['noJvmDiagnostics'] and not result['resourceGuard']['aborted']
    suites = [ET.parse(p).getroot() for p in sorted((folder / 'reports').rglob('TEST-*.xml'))]
    totals = {k: sum(int(s.get(k, '0')) for s in suites) for k in ('tests', 'failures', 'errors', 'skipped')}
    assert totals == result['tests']
    if label == 'negative-21':
        assert not result['passed'] and result['exitCode'] == 1 and totals == dict(tests=2, failures=2, errors=0, skipped=0)
    else:
        assert result['passed'] and result['exitCode'] == 0
        assert read(folder / 'source-hashes.json') == inputs
        assert totals == dict(tests=7 if label == 'focused-21' else 146, failures=0, errors=0, skipped=0)
    cases = Counter((c.get('classname'), c.get('name')) for s in suites for c in s.findall('testcase'))
    if label.startswith('final'):
        assert {s.get('name') for s in suites} == selection and previous <= cases and sum((cases - previous).values()) == 7
    all_cases[label] = cases
assert all_cases['final-21'] == all_cases['final-25']
assert all_cases['focused-21'] == all_cases['final-21'] - previous
measurements_path = root / 'docs/evidence/p1/default-capacity/measurements.json'
assert read_measurements(work / 'final-21/maven.log') == read_measurements(work / 'final-25/maven.log') == read(measurements_path)
out = root / 'docs/evidence/p1/capacity-admission'
out.mkdir(parents=True, exist_ok=False)
(out / '.gitattributes').write_text('* -text -whitespace\n')
for name in ('archive.py', 'verify.py', 'run.py', 'wait_run.py', 'run_finals.py', 'dependencies.py',
             'base.json', 'selection.json', 'baseline.json', 'admission.jsonl', 'measurements.py'):
    shutil.copy2(work / name, out / name)
def zip_files(path, folder, names):
    with zipfile.ZipFile(path, 'x', zipfile.ZIP_DEFLATED) as z:
        for name in names: z.write(folder / name, name)
for label in all_cases:
    src = work / label
    dst = out / label
    dst.mkdir()
    for name in ('result.json', 'source-hashes.json', 'compiled-hashes.json', 'test-dependencies.json',
                 'provider-dependencies.json', 'maven.log'):
        shutil.copy2(src / name, dst / name)
    zip_files(dst / 'source.zip', src / 'source', read(src / 'source-hashes.json'))
    zip_files(dst / 'compiled.zip', src / 'source', read(src / 'compiled-hashes.json'))
    zip_files(dst / 'reports.zip', src / 'reports',
              [p.relative_to(src / 'reports').as_posix() for p in sorted((src / 'reports').rglob('TEST-*.xml'))])
tracked = set(subprocess.check_output(['git', 'ls-tree', '-r', '--name-only', base], cwd=root, text=True).splitlines())
changed = {}
parent = {}
for name, digest in inputs.items():
    if name not in tracked:
        changed[name] = digest
        continue
    old = subprocess.check_output(['git', 'show', base + ':' + name], cwd=root)
    if old.replace(b'\r\n', b'\n') != (root / name).read_bytes().replace(b'\r\n', b'\n'):
        changed[name] = digest
        parent[name] = old
assert len(changed) == 4 and len(parent) == 2
with zipfile.ZipFile(out / 'parent-changed-source.zip', 'x', zipfile.ZIP_DEFLATED) as z:
    for name, data in parent.items(): z.writestr(name, data)
for index, command in enumerate(([sys.executable, 'scripts/check_boundaries.py'], ['git', 'diff', '--check'])):
    result = subprocess.run(command, cwd=root, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    (out / f'check-{index}.log').write_bytes(result.stdout)
    assert result.returncode == 0
summary = dict(baseCommit=base, recordedAt=datetime.now(timezone.utc).isoformat(), newTests=7,
    relatedTestsPerJdk=146, relatedClassesPerJdk=6, previousRelatedCasesPreserved=139,
    sourceInputs=403, defaultInputs=len(builder.build_input_hashes(root)), originalReports=14,
    previousDefaultMeasurements=measurements_path.relative_to(root).as_posix(),
    previousDefaultMeasurementsSha256=sha(measurements_path),
    sourceSha256=changed,
    compiledFilesPerJdk={jdk: len(read(work / f'final-{jdk}/compiled-hashes.json')) for jdk in ('21', '25')},
    limits=[
        'Unmodified committed production reproduced2 admission failures. A valid9x5/4agent/actionInterval1/duration3000/energy100000/nodeStock100000 configuration first fails an actual periodic4MiB save atstep1700;step1600 retains4008325bytes. Old NEW/RESUME paths admit it. Final RESUME regression strengthened its startingcheckpoint fromstep1 to1600 and added exact incremental-byte prediction assertions;both original and final test sources retained.',
        'New and resumed runs forecast the exact deterministic empty-input continuation on the existing owner worker before publishing initial evidence or advancing saved history. The first forecast snapshot exceeding4MiB rejects the run and preserves prior files;read-only replay remains available. No duration truncation or engine/schema change. Every future tick is checked because stop/shutdown may save between100stepperiods.',
        'Capacity accounting serializes each immutable replay frame/ledgerattempt once;the small changing header excludes those arrays then includes their exact JSON field/comma/array overhead. Tests compare the first predicted overflow byte count with a full actual JSON serialization and check the preceding tick fits. Forecast clones/replays existing state;its CPU and bounded additional memory delay the same serial worker. It checks interruption before forecast and between future steps;existing restore is not newly made interruptible. No production latency claim.',
        'Evidence writers now stop serialization at4MiB before opening a temporary file and use8KiB FileChannel chunks to bound native staging. Valid v1 bytes/reader semantics remain compatible. IO save failures retain existing frozen/retry behavior;capacity failure ends admission with an explicit step/limit message.',
        'Seven new cases cover NEW/RESUME rejection/preservation/exactprediction,near-limit permitted NEW/RESUME without changing configuration,short customrun,read-only replay and interrupted admission. Focused7 first passed;eachJDK then independently compiled8modules and passed146 relatedtests/6classes,retaining139 previous cases including99defaultcapacityscenarios and worker shutdown. Full1556/133inventory is not executed;not Maven verify/package.',
        'SerialMaven in-process192MiBheap/128MiBmeta/512KiBstack;1000MiBphysical+commit,nootherJava,1024MiBdisk admission;384MiBmemory/128MiBdisk/1200s owned-tree guard. API cache bytes checked;upstream not rebuilt. No other process modified,nohistoricalcleanup/compression,server,candidate,acceptance,release orpush.'
    ])
(out / 'summary.json').write_text(json.dumps(summary, indent=2) + '\n')
manifest = {p.relative_to(out).as_posix(): dict(bytes=p.stat().st_size, sha256=sha(p))
            for p in sorted(out.rglob('*')) if p.is_file()}
(out / 'manifest.json').write_text(json.dumps(manifest, indent=2) + '\n')
print(json.dumps(dict(files=len(manifest), newTests=7, relatedTestsPerJdk=146, classes=6, originalReports=14)))
