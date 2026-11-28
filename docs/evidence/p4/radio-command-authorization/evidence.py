from collections import Counter
from datetime import datetime, timezone
from pathlib import Path
import fnmatch, hashlib, json, os, shutil, subprocess, sys, zipfile
import xml.etree.ElementTree as ET

root = Path.cwd()
work = root / '.work/radio-command-authorization'
out = root / 'docs/evidence/p4/radio-command-authorization'
sys.path.insert(0, str(root / 'scripts'))
import build_release_candidate as builder

labels = ('focused-21', 'final-21', 'final-25')
finals = labels[1:]

def read(p): return json.loads(p.read_text(encoding='utf-8-sig'))
def sha(data): return hashlib.sha256(data).hexdigest()
def write(p, data): p.write_text(json.dumps(data, indent=2, ensure_ascii=False) + '\n', encoding='utf-8')
def norm(p): return os.path.normcase(os.path.normpath(p))

def parse(path, properties=True):
    cases = Counter(); suites = set(); jars = set(); versions = set(); failed = []
    totals = dict(tests=0, failures=0, errors=0, skipped=0)
    with zipfile.ZipFile(path) as z:
        for name in z.namelist():
            suite = ET.fromstring(z.read(name))
            assert suite.tag == 'testsuite' and suite.get('name') not in suites
            suites.add(suite.get('name'))
            for key in totals: totals[key] += int(suite.get(key, '0'))
            for case in suite.findall('testcase'):
                identity = (case.get('classname'), case.get('name')); cases[identity] += 1
                if case.find('failure') is not None or case.find('error') is not None: failed.append(identity)
            if properties:
                props = {p.get('name'): p.get('value') for p in suite.find('properties')}
                jars.update(p for p in props['surefire.test.class.path'].split(';') if p.endswith('.jar'))
                versions.add(props['java.specification.version'])
    assert totals['tests'] == sum(cases.values()) and all(n == 1 for n in cases.values())
    return dict(cases=cases, suites=suites, jars=jars, versions=versions, failed=failed, totals=totals)

baseline_record = read(work / 'selected-baseline.json') if '--verify' not in sys.argv else read(out / 'selected-baseline.json')
baseline = Counter()
for name in baseline_record['archives']:
    data = parse(root / name, False)
    assert not data['failed'] and not any(data['totals'][k] for k in ('failures', 'errors', 'skipped'))
    baseline |= Counter({case: n for case, n in data['cases'].items()
                         if any(fnmatch.fnmatchcase(case[0].rsplit('.', 1)[-1], pat) for pat in baseline_record['patterns'])})
assert sorted(baseline) == [tuple(case) for case in baseline_record['cases']]
assert sum(baseline.values()) == 158

def validate_runs():
    records = {label: parse(out / label / 'reports.zip') for label in labels}
    for label, data in records.items():
        assert data['versions'] == {label[-2:]}
        result = read(out / label / 'result.json')
        assert result['tests'] == data['totals'] and result['reports'] == len(data['suites']) and result['sourceUnchanged']
        assert result['passed'] == (label in finals) and result['exitCode'] == (0 if label in finals else 1)
    first = records['focused-21']
    assert first['totals'] == dict(tests=179, failures=21, errors=0, skipped=0) and len(first['suites']) == 22
    assert all(c[0] == 'dev.stargenesis.paper.communication.RadioCommandAuthorizationTest' for c in first['failed'])
    with zipfile.ZipFile(out/'focused-21/reports.zip') as z:
        for name in z.namelist():
            for failure in ET.fromstring(z.read(name)).iter('failure'):
                assert 'java.lang.AssertionError: namespace' in failure.text
    for label in finals:
        data = records[label]
        assert data['totals'] == dict(tests=181, failures=0, errors=0, skipped=0) and len(data['suites']) == 22
        assert not baseline - data['cases']
    assert records['final-21']['cases'] == records['final-25']['cases']
    assert not first['cases'] - records['final-21']['cases']
    return records

if '--verify' not in sys.argv:
    base = read(work / 'base.json')['baseCommit']
    assert subprocess.check_output(['git', 'rev-parse', 'HEAD'], text=True).strip() == base
    inputs = read(work / 'final-21/source-hashes.json')
    assert len(inputs) == 360 and inputs == read(work / 'final-25/source-hashes.json') == builder.build_input_hashes(root)
    out.mkdir(parents=True, exist_ok=False)
    (out / '.gitattributes').write_text('* -text -whitespace\n')
    previous = None
    for label in labels:
        source = work / label; target = out / label; target.mkdir()
        captured = read(source / 'source-hashes.json')
        assert captured.keys() == inputs.keys()
        builder.verify_build_inputs(source / 'source', (), captured)
        if label == 'final-21':
            assert {name for name in captured if captured[name] != previous[name]} == {
                'stargenesis-paper/src/test/java/dev/stargenesis/paper/communication/RadioCommandAuthorizationTest.java'}
        elif label == 'final-25': assert captured == previous
        previous = captured
        for name in ('source-hashes.json', 'result.json', 'maven.log'): shutil.copy2(source / name, target / name)
        with zipfile.ZipFile(target / 'reports.zip', 'x', compression=zipfile.ZIP_DEFLATED, compresslevel=6) as z:
            for p in sorted((source / 'reports').rglob('TEST-*.xml')): z.write(p, p.relative_to(source / 'reports').as_posix())
        if label != 'final-25':
            destination = out / 'source.zip' if label == 'final-21' else target / 'source.zip'
            with zipfile.ZipFile(destination, 'x', compression=zipfile.ZIP_DEFLATED, compresslevel=6) as z:
                for name, expected in sorted(captured.items()):
                    data = (source / 'source' / name).read_bytes(); assert sha(data) == expected; z.writestr(name, data)
    records = validate_runs()
    known = read(root / 'docs/evidence/p11/default-unit-closure/runtime-21.json')['dependencySha256']
    known = {norm(p): v for p, v in known.items()}
    dependencies = {}
    for label, data in records.items():
        dependencies[label] = {}
        for name in sorted(data['jars']):
            value = sha(Path(name).read_bytes()); assert value == known[norm(name)], name
            dependencies[label][name] = value
    write(out / 'dependencies.json', dependencies)
    write(out / 'source-hashes.json', inputs)
    for name in ('selected-baseline.json', 'validate.py', 'run_when_available.py', 'admission.jsonl', 'evidence.py', 'disk-admission-basis.json', 'initial-validate.py'):
        shutil.copy2(work / name, out / name)
    with zipfile.ZipFile(out / 'compression.zip', 'x', compression=zipfile.ZIP_DEFLATED, compresslevel=6) as z:
        for p in sorted(work.glob('compression-*')): z.write(p, p.name)
        z.write(work / 'compression.log', 'compression.log')
    checks = []
    for cmd in ([sys.executable, 'scripts/check_boundaries.py'], ['git', 'diff', '--check']):
        result = subprocess.run(cmd, capture_output=True, text=True, encoding='utf-8', errors='replace')
        checks.append(dict(command=cmd, exitCode=result.returncode, stdout=result.stdout, stderr=result.stderr))
        assert result.returncode == 0
    write(out / 'checks.json', checks)
    previous = read(root / 'docs/evidence/p10/signed-program-entry/source-hashes.json')
    assert not previous.keys() - inputs.keys()
    assert previous['stargenesis-design/src/main/resources/schemas/typed_program.schema.json'] == inputs['stargenesis-design/src/main/resources/schemas/typed_program.schema.json']
    compression_results = [read(p) for p in sorted(work.glob('compression*-result.json'))]
    assert all(r['passed'] and r['noDeletion'] for r in compression_results)
    write(out / 'summary.json', dict(recordedAt=datetime.now(timezone.utc).isoformat(), baseCommit=base,
        testsPerJdk=181, suitesPerJdk=22, newTests=23, previousRelatedCasesPreserved=158,
        sourceInputs=360, archivedOriginalReports=66,
        changedInputs={name: value for name, value in inputs.items() if previous.get(name) != value},
        newTestCases=sorted(records['final-21']['cases'] - baseline),
        baselineReportArchives={name: sha((root / name).read_bytes()) for name in baseline_record['archives']},
        dependencyJarsCheckedAfterRuns={label: len(data) for label, data in dependencies.items()},
        diskObservations={label: read(out/label/'result.json')['diskObservation'] for label in finals},
        compressionFilesVerified=sum(r['filesVerified'] for r in compression_results),
        validationMode='Final JDK21/25 each independently compiled five default modules from identical360 inputs and passed181 related cases/22 suites. All158 prior selected cases retained;23 new. Initial179 cases had21 failures:all new tests failed initialization because strictPlugin proxy omitted currentPaper namespace(). Production bytes unchanged;fixed fixture and added2 inbox/ack permission-withdrawal tests. All original reports and source snapshots retained.',
        resourceMode='Serial192MiB heap/128MiB metaspace,1000MiB physical+commit and no otherJava processes. Initial disk admission256MiB;focused final runner192MiB based on128MiB journal cap plus64MiB build/headroom reserve,with0.25s disk sampling;full/candidate limits unchanged. Only owned completed validation trees compressed via NTFS and cold-copy LZX;all persisted hashes/sizes checked unchanged. No deletions and no attributing free-space fluctuations solely to compression.',
        scope='P4 player command authorization on owning region both at admission and immediately before entering service. Radio permission and additional rotate manage permission;per-line response rechecks current player,connection,region,plugin and server.5s authorization wait/30s start expiry;late or repeated callbacks rejected;close cancels wait and retains final checkpoint. Runtime still uses same serial worker,128 pending queue,pinned built-in definitions,wire/journal schemas and immutable identities. Authorization is a snapshot;already started operations may commit after withdrawal. No signed Protocol/Contract consumer,server,candidate,acceptance or push.',
        inventoryExpectation=dict(defaultTests=1238, defaultSuites=122, allProfileTests=1296, allProfileSuites=126, fullCurrentRun=False)))
    write(out / 'manifest.json', {p.relative_to(out).as_posix(): dict(bytes=p.stat().st_size, sha256=sha(p.read_bytes()))
          for p in out.rglob('*') if p.is_file()})

manifest = read(out / 'manifest.json')
assert set(manifest) == {p.relative_to(out).as_posix() for p in out.rglob('*') if p.is_file() and p.name != 'manifest.json'}
for name, value in manifest.items():
    data = (out / name).read_bytes(); assert len(data) == value['bytes'] and sha(data) == value['sha256'], name
inputs = read(out / 'source-hashes.json'); assert len(inputs) == 360 and inputs == builder.build_input_hashes(root)
with zipfile.ZipFile(out / 'source.zip') as z:
    assert {name: sha(z.read(name)) for name in z.namelist()} == inputs
    if '--staged' in sys.argv:
        for name in inputs:
            staged = subprocess.check_output(['git', 'show', ':' + name])
            assert staged.replace(b'\r\n', b'\n') == z.read(name).replace(b'\r\n', b'\n'), name
for label in labels[:1]:
    with zipfile.ZipFile(out / label / 'source.zip') as z:
        assert {name: sha(z.read(name)) for name in z.namelist()} == read(out / label / 'source-hashes.json')
records = validate_runs(); summary = read(out / 'summary.json')
assert [list(case) for case in sorted(records['final-21']['cases'] - baseline)] == summary['newTestCases']
assert len(summary['newTestCases']) == 23
for name, value in summary['baselineReportArchives'].items(): assert sha((root / name).read_bytes()) == value
for label, data in read(out / 'dependencies.json').items():
    for name, value in data.items(): assert sha(Path(name).read_bytes()) == value, name
assert all(check['exitCode'] == 0 for check in read(out / 'checks.json'))
with zipfile.ZipFile(out / 'compression.zip') as z:
    results = [json.loads(z.read(name)) for name in z.namelist() if name.endswith('-result.json')]
    assert all(r['passed'] and r['noDeletion'] for r in results)
    assert sum(r['filesVerified'] for r in results) == summary['compressionFilesVerified']
print(json.dumps(dict(passed=True, files=len(manifest), sourceInputs=360, testsPerJdk=181, newTests=23, archivedOriginalReports=66)))
