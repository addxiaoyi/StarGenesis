from collections import Counter
from datetime import datetime, timezone
from pathlib import Path
import hashlib, json, os, shutil, subprocess, sys, zipfile
import xml.etree.ElementTree as ET

root = Path(__file__).resolve().parents[2]
work = Path(__file__).resolve().parent
sys.path.insert(0, str(root / 'scripts'))
import build_release_candidate as builder

def read(path): return json.loads(path.read_text(encoding='utf-8-sig'))
def sha(data): return hashlib.sha256(data).hexdigest()
def write(path, value): path.write_text(json.dumps(value, indent=2, ensure_ascii=False) + '\n', encoding='utf-8')
def cases(suite): return Counter((case.get('classname'), case.get('name')) for case in suite.findall('testcase'))
def normalized(path): return os.path.normcase(os.path.normpath(path))

base = read(work / 'base.json')['baseCommit']
assert subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=root, text=True).strip() == base
inputs = read(work / 'focused-21/source-hashes.json')
assert len(inputs) == 333 and inputs == read(work / 'focused-25/source-hashes.json') == builder.build_input_hashes(root)
previous = read(root / 'docs/evidence/p11/default-unit-closure/runtime-21.json')
changed = {name: digest for name, digest in inputs.items() if previous['sourceInputs'].get(name) != digest}
assert len(changed) == 8 and len(inputs.keys() - previous['sourceInputs'].keys()) == 6
assert not previous['sourceInputs'].keys() - inputs.keys()
known_dependencies = {normalized(name): digest for name, digest in previous['dependencySha256'].items()}
baseline_path = root / 'docs/evidence/p9/review-cancellation/focused-21/reports.zip'
baseline = Counter()
with zipfile.ZipFile(baseline_path) as archive:
    for name in archive.namelist(): baseline.update(cases(ET.fromstring(archive.read(name))))
assert sum(baseline.values()) == 274

out = root / 'docs/evidence/p9/binding-migration'
out.mkdir(parents=True, exist_ok=False)
(out / '.gitattributes').write_text('* -text -whitespace\n', encoding='utf-8')
observed = {}
dependencies = {}
for jdk in ('21', '25'):
    label = 'focused-' + jdk
    source = work / label
    result = read(source / 'result.json')
    assert result['passed'] and result['exitCode'] == 0 and result['sourceUnchanged']
    assert result['tests'] == dict(tests=297, failures=0, errors=0, skipped=0) and result['reports'] == 24
    builder.verify_build_inputs(source / 'source', (), inputs)
    reports = sorted((source / 'reports').rglob('TEST-*.xml'))
    assert len(reports) == 24
    seen = Counter()
    jar_paths = set()
    for report in reports:
        suite = ET.parse(report).getroot()
        assert all(int(suite.get(key, '0')) == 0 for key in ('failures', 'errors', 'skipped'))
        seen.update(cases(suite))
        properties = {prop.get('name'): prop.get('value') for prop in suite.find('properties')}
        assert properties['java.specification.version'] == jdk
        jar_paths.update(name for name in properties['surefire.test.class.path'].split(';') if name.endswith('.jar'))
    assert sum(seen.values()) == 297 and not baseline - seen
    new = seen - baseline
    assert sum(new.values()) == 23 and all(name[0].endswith('.SettlementBindingMigrationTest') for name in new)
    observed[jdk] = seen
    current = {name: sha(Path(name).read_bytes()) for name in sorted(jar_paths)}
    assert all(known_dependencies[normalized(name)] == digest for name, digest in current.items())
    dependencies[jdk] = current
    target = out / label
    target.mkdir()
    for name in ('result.json', 'maven.log', 'source-hashes.json'): shutil.copy2(source / name, target / name)
    with zipfile.ZipFile(target / 'reports.zip', 'x', zipfile.ZIP_DEFLATED) as archive:
        for report in reports: archive.write(report, report.relative_to(source / 'reports').as_posix())
assert observed['21'] == observed['25'] and dependencies['21'] == dependencies['25']

with zipfile.ZipFile(out / 'source.zip', 'x', zipfile.ZIP_DEFLATED) as archive:
    for name in inputs: archive.write(root / name, name)
write(out / 'source-hashes.json', inputs)
write(out / 'dependencies.json', {'checkedAfterRuns': dependencies, 'baselineMetadata': {
    'path': 'docs/evidence/p11/default-unit-closure/runtime-21.json',
    'sha256': sha((root / 'docs/evidence/p11/default-unit-closure/runtime-21.json').read_bytes())}})
checks = []
for cmd in ([str(root / '.work/python-3.12.10/python.exe'), 'scripts/check_boundaries.py'], ['git', 'diff', '--check']):
    completed = subprocess.run(cmd, cwd=root, text=True, capture_output=True)
    checks.append(dict(command=cmd, exitCode=completed.returncode, stdout=completed.stdout, stderr=completed.stderr))
    assert completed.returncode == 0
write(out / 'checks.json', checks)

compression = [read(work / name) for name in ('compression.json', 'compression-2.json')]
assert all(item['verifiedUnchanged'] and not item['changed'] and not item['added']
           and all(call['exitCode'] == 0 for call in item['calls']) for item in compression)
with zipfile.ZipFile(out / 'resource-records.zip', 'x', zipfile.ZIP_DEFLATED) as archive:
    for path in work.iterdir():
        if path.is_file() and (path.name.startswith(('compress', 'space-before')) or path.name == 'admission.jsonl'):
            archive.write(path, path.name)
for name in ('base.json', 'validate.py', 'run_when_available.py', 'archive.py', 'verify.py'):
    shutil.copy2(work / name, out / name)
summary = dict(recordedAt=datetime.now(timezone.utc).isoformat(), baseCommit=base,
    newTests=23, testsPerJdk=297, suitesPerJdk=24, existingRelatedCasesPreserved=274,
    sourceInputs=len(inputs), changedSourceInputs=changed, archivedOriginalReports=48,
    newTestCases=[list(case) for case in sorted(observed['21'] - baseline)],
    baselineReports={'path': baseline_path.relative_to(root).as_posix(), 'sha256': sha(baseline_path.read_bytes())},
    dependencyJarsCheckedAfterRuns=len(dependencies['21']),
    validationMode='Each JDK independently compiled five base modules from identical333 inputs;297 related cases perJDK. This is focused unit validation,not a complete default/optional suite or Maven verify/candidate build. NewAPI has no old-runtime negative comparison.',
    resourceMode='Serial192MiB heap/128MiB metaspace;1000MiB physical+commit,256MiB disk,no otherJava admission. First35 checks timed out before launching tests;the wrapper printed its no-slot message and PowerShell reported exit1. Both actual Java runs completed successfully.',
    compressedFiles=sum(item['files'] for item in compression),
    compressionNote='Five owned historical temporary directories compressed without deletion;all10179 files retain their persisted size/hash. Concurrent disk activity prevents attributing free-space changes solely to compression.',
    scope='Explicit independently authorized legacyv1/v2 binding migration and atomicv4 audit only. No production migration policy,trust root,provider,server,command,candidate,acceptance or push.',
    limits='Full original semantic source/history retained in audit within existing64KiB limit;large legacy files may be rejected. Rawsource SHA is not authentication. Policy/commit checks are not an atomic external authorization lease. Oldversions rejectv4.',
    inventoryExpectation=dict(defaultTests=1012, defaultSuites=112, allProfileTests=1070, allProfileSuites=116, fullCurrentRun=False))
write(out / 'summary.json', summary)
manifest = {path.relative_to(out).as_posix(): dict(bytes=path.stat().st_size, sha256=sha(path.read_bytes()))
            for path in out.rglob('*') if path.is_file()}
write(out / 'manifest.json', manifest)
print(json.dumps(dict(archived=True, files=len(manifest), testsPerJdk=297, newTests=23, inputs=len(inputs),
                     dependencyJars=len(dependencies['21'])), indent=2))
