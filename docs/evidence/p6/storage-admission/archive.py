from pathlib import Path
from datetime import datetime, timezone
from collections import Counter
import hashlib, json, shutil, subprocess, sys, xml.etree.ElementTree as ET, zipfile
sys.dont_write_bytecode = True

root = Path(__file__).resolve().parents[2]
work = Path(__file__).resolve().parent
sys.path.insert(0, str(root / 'scripts'))
import build_release_candidate as builder
read = lambda p: json.loads(p.read_text(encoding='utf-8-sig'))
sha = lambda p: hashlib.sha256(p.read_bytes()).hexdigest()
base = read(work / 'base.json')['baseCommit']
assert subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=root, text=True).strip() == base
inputs = builder.build_input_hashes(root, tuple(builder.PROFILES))
assert len(inputs) == 405
selection = read(work / 'selection.json')
previous = Counter(tuple(c) for c in read(work / 'baseline.json')['cases'])
assert len(selection['classes']) == 8 and sum(previous.values()) == 56
cases = {}
labels = ('negative-21', 'focused-21', 'final-21', 'final-25')
expected = {'negative-21': (2, 1, 0), 'focused-21': (12, 0, 1), 'final-21': (68, 0, 0), 'final-25': (68, 0, 0)}
for label in labels:
    folder = work / label
    result = read(folder / 'result.json')
    assert result['sourceUnchanged'] and result['dependenciesUnchanged'] and result['noJvmDiagnostics'] and not result['resourceGuard']['aborted']
    suites = [ET.parse(p).getroot() for p in sorted((folder / 'reports').rglob('TEST-*.xml'))]
    totals = {k: sum(int(s.get(k, '0')) for s in suites) for k in ('tests', 'failures', 'errors', 'skipped')}
    n, f, e = expected[label]
    assert totals == result['tests'] == dict(tests=n, failures=f, errors=e, skipped=0)
    assert result['passed'] == label.startswith('final') and result['exitCode'] == (0 if label.startswith('final') else 1)
    cases[label] = Counter((c.get('classname'), c.get('name')) for s in suites for c in s.findall('testcase'))
    if label.startswith('final'):
        assert read(folder / 'source-hashes.json') == inputs
        assert {s.get('name') for s in suites} == set(selection['classes'])
        assert previous <= cases[label] and sum((cases[label] - previous).values()) == 12
assert cases['final-21'] == cases['final-25'] and cases['focused-21'] == cases['final-21'] - previous
out = root / 'docs/evidence/p6/storage-admission'
out.mkdir(parents=True, exist_ok=False)
(out / '.gitattributes').write_text('* -text -whitespace\n')
for name in ('archive.py', 'verify.py', 'run.py', 'wait_run.py', 'run_finals.py', 'dependencies.py',
             'base.json', 'selection.json', 'baseline.json', 'admission.jsonl', 'prepare_selection.py'):
    shutil.copy2(work / name, out / name)

def zip_files(path, folder, names):
    with zipfile.ZipFile(path, 'x', zipfile.ZIP_DEFLATED) as z:
        for name in names: z.write(folder / name, name)

for label in labels:
    src, dst = work / label, out / label
    dst.mkdir()
    for name in ('result.json', 'source-hashes.json', 'compiled-hashes.json', 'test-dependencies.json', 'provider-dependencies.json', 'maven.log'):
        shutil.copy2(src / name, dst / name)
    zip_files(dst / 'source.zip', src / 'source', read(src / 'source-hashes.json'))
    zip_files(dst / 'compiled.zip', src / 'source', read(src / 'compiled-hashes.json'))
    zip_files(dst / 'reports.zip', src / 'reports', [p.relative_to(src / 'reports').as_posix() for p in sorted((src / 'reports').rglob('TEST-*.xml'))])
tracked = set(subprocess.check_output(['git', 'ls-tree', '-r', '--name-only', base], cwd=root, text=True).splitlines())
changed, parent = {}, {}
for name, digest in inputs.items():
    if name not in tracked:
        changed[name] = digest
        continue
    old = subprocess.check_output(['git', 'show', base + ':' + name], cwd=root)
    if old.replace(b'\r\n', b'\n') != (root / name).read_bytes().replace(b'\r\n', b'\n'):
        changed[name], parent[name] = digest, old
assert len(changed) == 4 and len(parent) == 2
with zipfile.ZipFile(out / 'parent-changed-source.zip', 'x', zipfile.ZIP_DEFLATED) as z:
    for name, data in parent.items(): z.writestr(name, data)
for index, command in enumerate(([sys.executable, 'scripts/check_boundaries.py'], ['git', 'diff', '--check'])):
    result = subprocess.run(command, cwd=root, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    (out / f'check-{index}.log').write_bytes(result.stdout)
    assert result.returncode == 0
measurements = {}
for jdk in ('21', '25'):
    rows = [line.decode('ascii') for line in (work / f'final-{jdk}/maven.log').read_bytes().splitlines() if line.startswith(b'P6_STORAGE ')]
    assert len(rows) == 8
    measurements[jdk] = sorted(rows)
assert measurements['21'] == measurements['25']
(out / 'measurements.json').write_text(json.dumps(measurements, indent=2) + '\n')
summary = dict(baseCommit=base, recordedAt=datetime.now(timezone.utc).isoformat(), newTests=12,
    relatedTestsPerJdk=68, relatedClassesPerJdk=8, previousRelatedCasesPreserved=56,
    sourceInputs=405, defaultInputs=len(builder.build_input_hashes(root)), originalReports=18,
    sourceSha256=changed, compiledFilesPerJdk={jdk: len(read(work / f'final-{jdk}/compiled-hashes.json')) for jdk in ('21', '25')},
    limits=[
        'Unmodified committed production admitted a new default match into a catalog with only673bytes free. A separately saved unreserved673byte initial replay fills the64MiB catalog and the next real action cannot save. Negative batch:2tests,1expected admission failure;all originalbytes remain readable on rejected update.',
        'FactoryService starts now use create admission. Fixed v1/v2 engine bounds cover the actual envelope, every maximum action frame, and a conservative whole-run event count(maxTicks+2*auctionCloseTick+13*maxOrders+4). Each event has<=4ASCII fields,keys<=12characters,values<=50characters and the longest emitted event type. The bound includes array separators. Current configmaxima remain admissible without shortening or engine/schema changes.',
        'Create reconstructs every active reservation from saved config plus actual file size;terminal history charges actual bytes only. File8MiB/catalog64MiB/count256limits unchanged. Existing/imported saves retain actual-byte compatibility. This is cooperative logical catalog admission under the existing ownerworker directory lease,not physical free-space reservation or a guarantee against noncooperating writers,legacy overcommit,disk/atomicIO failures. Admission adds bounded fullcatalog decoding on that worker;no latency claim.',
        'Twelve new cases cover rejected start/selection preservation and prune/retry,rejected existing save byte preservation,six v1/v2 maximum200tick64order runs with0/500/1000permille faults,recovered active reservations and terminal release in bothversions,exact-byte admission plus100default checkpoints,and duplicate/nonempty create rejection. Maxactual290365bytes;maximum tested bound524336bytes;default bound436517bytes. Measurements agree acrossJDKs. This is source-derived bounded-engine coverage,not exhaustive action-sequence enumeration or load testing.',
        'Initial focused12 run had one testfixture error:legacy firstreservation was16bytes smaller than current-engine reservation. Corrected the post-completion fixture to budget two current reservations plus exact firstterminal bytes;production unchanged. Both initial/final sources and original XML preserved. Final tests also exercise successful service retry after pruning a completed fixture.',
        'EachJDK freshly compiled8modules and passed68related tests/8classes,retaining56prior cases. Full1568/134inventory remains unexecuted;lastfull1437/130 is historical. No Maven verify/package,candidate,server,actual acceptance,release orpush.',
        'Serial in-process Maven192MiBheap/128MiBmeta/512KiBstack;1000MiBphysical+commit,nootherJava,1024MiBdisk admission;384MiBmemory/128MiBdisk/1200s owned-tree guard. Cached providerAPI byte identities checked,no upstream rebuild. No other process modified and no historicalcleanup/compression.'
    ])
(out / 'summary.json').write_text(json.dumps(summary, indent=2) + '\n')
manifest = {p.relative_to(out).as_posix(): dict(bytes=p.stat().st_size, sha256=sha(p)) for p in sorted(out.rglob('*')) if p.is_file()}
(out / 'manifest.json').write_text(json.dumps(manifest, indent=2) + '\n')
print(json.dumps(dict(files=len(manifest), newTests=12, relatedTestsPerJdk=68, classes=8, originalReports=18)))
