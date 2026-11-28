from collections import Counter
from datetime import datetime, timezone
from pathlib import Path
import fnmatch, hashlib, json, os, shutil, subprocess, sys, zipfile
import xml.etree.ElementTree as ET

root = Path.cwd()
work = root / '.work/signed-radio-profile'
out = root / 'docs/evidence/p10/signed-radio-profile'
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
assert sum(baseline.values()) == 209

def validate_runs():
    records = {label: parse(out / label / 'reports.zip') for label in labels}
    for label, data in records.items():
        assert data['versions'] == {label[-2:]}
        result = read(out / label / 'result.json')
        assert result['tests'] == data['totals'] and result['reports'] == len(data['suites']) and result['sourceUnchanged']
        assert result['passed'] == (label in finals) and result['exitCode'] == (0 if label in finals else 1)
        assert not baseline - data['cases']
    first = records['focused-21']
    assert first['totals'] == dict(tests=238, failures=1, errors=0, skipped=0) and len(first['suites']) == 28
    assert first['failed'] == [('dev.stargenesis.paper.communication.RadioAcknowledgementTest',
                               'ambiguousLegacySelectionRemainsRejectedAfterDiskReloadAndEitherSendOrder')]
    for label in finals:
        data = records[label]
        assert data['totals'] == dict(tests=243, failures=0, errors=0, skipped=0) and len(data['suites']) == 28
    assert records['final-21']['cases'] == records['final-25']['cases']
    removed = first['cases'] - records['final-21']['cases']
    assert list(removed) == [('dev.stargenesis.paper.communication.SignedRadioProfileTest',
                             'sameNamespaceCannotChangeOwnerDefinitionOrPublisherEvenWhenEmpty')]
    return records

if '--verify' not in sys.argv:
    base = read(work / 'base.json')['baseCommit']
    assert subprocess.check_output(['git', 'rev-parse', 'HEAD'], text=True).strip() == base
    inputs = read(work / 'final-21/source-hashes.json')
    assert len(inputs) == 365 and inputs == read(work / 'final-25/source-hashes.json') == builder.build_input_hashes(root)
    for label in labels: assert 'endedAt' in read(work/label/'result.json')
    out.mkdir(parents=True, exist_ok=False)
    (out / '.gitattributes').write_text('* -text -whitespace\n')
    previous = None; delta = None
    for label in labels:
        source = work / label; target = out / label; target.mkdir()
        captured = read(source / 'source-hashes.json')
        assert captured.keys() == inputs.keys()
        builder.verify_build_inputs(source / 'source', (), captured)
        if label == 'final-21':
            delta = {name: captured[name] for name in captured if captured[name] != previous[name]}
            assert set(delta) == {
                'stargenesis-paper/src/main/java/dev/stargenesis/paper/communication/RadioAcknowledgement.java',
                'stargenesis-paper/src/main/java/dev/stargenesis/paper/communication/RadioPersistence.java',
                'stargenesis-paper/src/test/java/dev/stargenesis/paper/communication/SignedRadioProfileTest.java',
                'stargenesis-paper/src/test/java/dev/stargenesis/paper/communication/SignedRadioWorkflowTest.java'}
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
        assert len(dependencies[label]) == 68
    write(out / 'dependencies.json', dependencies)
    write(out / 'source-hashes.json', inputs)
    for name in ('selected-baseline.json', 'validate.py', 'run_when_available.py', 'admission.jsonl', 'evidence.py', 'disk-admission-basis.json'):
        shutil.copy2(work / name, out / name)
    with zipfile.ZipFile(out / 'compression.zip', 'x', compression=zipfile.ZIP_DEFLATED, compresslevel=6) as z:
        for p in sorted(work.glob('compression*')): z.write(p, p.name)
    checks = []
    for cmd in ([sys.executable, 'scripts/check_boundaries.py'], ['git', 'diff', '--check']):
        result = subprocess.run(cmd, capture_output=True, text=True, encoding='utf-8', errors='replace')
        checks.append(dict(command=cmd, exitCode=result.returncode, stdout=result.stdout, stderr=result.stderr)); assert result.returncode == 0
    write(out / 'checks.json', checks)
    previous = read(root / 'docs/evidence/p4/radio-command-authorization/source-hashes.json')
    assert not previous.keys() - inputs.keys()
    compression_results = [read(p) for p in sorted(work.glob('compression*-result.json'))]
    assert all(r['passed'] and r['noDeletion'] for r in compression_results)
    write(out / 'summary.json', dict(recordedAt=datetime.now(timezone.utc).isoformat(), baseCommit=base,
        testsPerJdk=243, suitesPerJdk=28, newTests=34, previousRelatedCasesPreserved=209,
        sourceInputs=365, archivedOriginalReports=84,
        changedInputs={name: value for name, value in inputs.items() if previous.get(name) != value},
        changedSinceInitial=delta,
        newTestCases=sorted(records['final-21']['cases'] - baseline),
        baselineReportArchives={name: sha((root / name).read_bytes()) for name in baseline_record['archives']},
        dependencyJarsCheckedAfterRuns={label: len(data) for label, data in dependencies.items()},
        diskObservations={label: read(out/label/'result.json')['diskObservation'] for label in labels},
        compressionFilesVerified=sum(r['filesVerified'] for r in compression_results),
        validationMode='FinalJDK21/25 each independently compiled five default modules from identical365 inputs and passed243 related cases/28 suites.209 prior cases retained;34 new. Initial238 cases had1 failure:existing ack ambiguity regression required concrete protocol IDs in error. Production now lists actual pending protocol IDs;also rejects persistence contract/protocol identity mismatch. Added5 tests and renamed1 new namespace test to state its actual assertions. All original reports and source snapshots retained.',
        resourceMode='Serial192MiB heap/128MiB metaspace,1000MiB physical+commit admission,no otherJava processes. Focused disk admission192MiB based on128MiB journal budget plus64MiB build/headroom reserve;0.25s disk sampling. Full/candidate thresholds unchanged. Owned completed validation trees only compressed;all recorded hashes/sizes unchanged. First LZX command omitted /F and skipped already compressed files;later /F recompressed. No deletion;free-space fluctuations not solely attributed to compression.',
        scope='P4/P10 default-off explicit administrator startup signed radio profile with publicRead+allowClone,exact IDs/hashes,three-definition closed dependency set,current signature checks per open.16 named directories with immutable owner/publisher/doc manifest,quota+publication lock,no rebind or orphan journal adoption;single active worker retains lease/capacity and original journal schemas. Generic32-field sending,selected chip/ack/inbox/timeout/rotation,strict persistence pins. Original builtin directory unchanged. Running definitions remain startup trust snapshots;revocation rejects next open,not live rollback. No server,provider,candidate,acceptance or push.',
        inventoryExpectation=dict(defaultTests=1272, defaultSuites=124, allProfileTests=1330, allProfileSuites=128, fullCurrentRun=False)))
    write(out / 'manifest.json', {p.relative_to(out).as_posix(): dict(bytes=p.stat().st_size, sha256=sha(p.read_bytes()))
          for p in out.rglob('*') if p.is_file()})

manifest = read(out / 'manifest.json')
assert set(manifest) == {p.relative_to(out).as_posix() for p in out.rglob('*') if p.is_file() and p.name != 'manifest.json'}
for name, value in manifest.items():
    data = (out / name).read_bytes(); assert len(data) == value['bytes'] and sha(data) == value['sha256'], name
inputs = read(out / 'source-hashes.json'); assert len(inputs) == 365 and inputs == builder.build_input_hashes(root)
with zipfile.ZipFile(out / 'source.zip') as z:
    assert {name: sha(z.read(name)) for name in z.namelist()} == inputs
    if '--staged' in sys.argv:
        for name in inputs:
            staged = subprocess.check_output(['git', 'show', ':' + name])
            assert staged.replace(b'\r\n', b'\n') == z.read(name).replace(b'\r\n', b'\n'), name
with zipfile.ZipFile(out / 'focused-21/source.zip') as z:
    assert {name: sha(z.read(name)) for name in z.namelist()} == read(out / 'focused-21/source-hashes.json')
records = validate_runs(); summary = read(out / 'summary.json')
assert [list(case) for case in sorted(records['final-21']['cases'] - baseline)] == summary['newTestCases']
assert len(summary['newTestCases']) == 34
for name, value in summary['baselineReportArchives'].items(): assert sha((root / name).read_bytes()) == value
for label, data in read(out / 'dependencies.json').items():
    for name, value in data.items(): assert sha(Path(name).read_bytes()) == value, name
assert all(check['exitCode'] == 0 for check in read(out / 'checks.json'))
with zipfile.ZipFile(out / 'compression.zip') as z:
    results = [json.loads(z.read(name)) for name in z.namelist() if name.endswith('-result.json')]
    assert all(r['passed'] and r['noDeletion'] for r in results)
    assert sum(r['filesVerified'] for r in results) == summary['compressionFilesVerified']
print(json.dumps(dict(passed=True, files=len(manifest), sourceInputs=365, testsPerJdk=243, newTests=34, archivedOriginalReports=84)))
