from collections import Counter
from datetime import datetime, timezone
from pathlib import Path
import fnmatch, hashlib, json, os, shutil, subprocess, sys, zipfile
import xml.etree.ElementTree as ET

root = Path.cwd()
work = root / '.work/signed-program-entry'
out = root / 'docs/evidence/p10/signed-program-entry'
sys.path.insert(0, str(root / 'scripts'))
import build_release_candidate as builder

labels = ('focused-21', 'final-21', 'verified-21', 'verified-25')
finals = labels[2:]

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
assert sum(baseline.values()) == 256

def validate_runs():
    records = {label: parse(out / label / 'reports.zip') for label in labels}
    for label, data in records.items():
        assert data['versions'] == {label[-2:]}
        result = read(out / label / 'result.json')
        assert result['tests'] == data['totals'] and result['reports'] == len(data['suites']) and result['sourceUnchanged']
        assert result['passed'] == (label in finals) and result['exitCode'] == (0 if label in finals else 1)
    first = records['focused-21']
    assert first['totals'] == dict(tests=71, failures=1, errors=0, skipped=0) and len(first['suites']) == 4
    assert first['failed'] == [('dev.stargenesis.design.TypedProgramCodecTest', 'v2RejectsCoercionDuplicateKeysAndUnknownVersions')]
    revised = records['final-21']
    assert revised['totals'] == dict(tests=297, failures=7, errors=0, skipped=0) and len(revised['suites']) == 22
    assert all(case[0] == 'dev.stargenesis.paper.design.DesignCommandRuntimeTest' for case in revised['failed'])
    for label in finals:
        data = records[label]
        assert data['totals'] == dict(tests=297, failures=0, errors=0, skipped=0) and len(data['suites']) == 22
        assert not baseline - data['cases']
    assert records['verified-21']['cases'] == records['verified-25']['cases'] == revised['cases']
    assert not first['cases'] - records['verified-21']['cases']
    return records

if '--verify' not in sys.argv:
    base = read(work / 'base.json')['baseCommit']
    assert subprocess.check_output(['git', 'rev-parse', 'HEAD'], text=True).strip() == base
    inputs = read(work / 'verified-21/source-hashes.json')
    assert len(inputs) == 358 and inputs == read(work / 'verified-25/source-hashes.json') == builder.build_input_hashes(root)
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
                'stargenesis-design/src/main/java/dev/stargenesis/design/TypedProgramCodec.java',
                'stargenesis-design/src/test/java/dev/stargenesis/design/TypedProgramCodecTest.java'}
        elif label == 'verified-21':
            assert {name for name in captured if captured[name] != previous[name]} == {
                'stargenesis-paper/src/test/java/dev/stargenesis/paper/design/DesignCommandRuntimeTest.java'}
        elif label == 'verified-25': assert captured == previous
        previous = captured
        for name in ('source-hashes.json', 'result.json', 'maven.log'): shutil.copy2(source / name, target / name)
        with zipfile.ZipFile(target / 'reports.zip', 'x', compression=zipfile.ZIP_DEFLATED, compresslevel=6) as z:
            for p in sorted((source / 'reports').rglob('TEST-*.xml')): z.write(p, p.relative_to(source / 'reports').as_posix())
        if label != 'verified-25':
            destination = out / 'source.zip' if label == 'verified-21' else target / 'source.zip'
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
    for name in ('selected-baseline.json', 'validate.py', 'run_when_available.py', 'admission.jsonl', 'evidence.py'):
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
    previous = read(root / 'docs/evidence/p10/signed-arena-entry/source-hashes.json')
    assert not previous.keys() - inputs.keys()
    assert previous['stargenesis-design/src/main/resources/schemas/typed_program.schema.json'] == inputs['stargenesis-design/src/main/resources/schemas/typed_program.schema.json']
    compression_results = [read(p) for p in sorted(work.glob('compression*-result.json'))]
    assert all(r['passed'] and r['noDeletion'] for r in compression_results)
    write(out / 'summary.json', dict(recordedAt=datetime.now(timezone.utc).isoformat(), baseCommit=base,
        testsPerJdk=297, suitesPerJdk=22, newTests=41, previousRelatedCasesPreserved=256,
        sourceInputs=358, archivedOriginalReports=70,
        changedInputs={name: value for name, value in inputs.items() if previous.get(name) != value},
        newTestCases=sorted(records['verified-21']['cases'] - baseline),
        baselineReportArchives={name: sha((root / name).read_bytes()) for name in baseline_record['archives']},
        dependencyJarsCheckedAfterRuns={label: len(data) for label, data in dependencies.items()},
        compressionFilesVerified=sum(r['filesVerified'] for r in compression_results),
        validationMode='Final JDK21/25 each independently compiled five default modules from identical358 inputs and passed297 related cases/22 suites. All256 prior selected cases retained;41 new. First71-case design run failed1 coercion assertion:Jackson converted numeric publisherKeyId to String. Explicit Textual coercion rejection and instruction-parameter regression fixed this. Next297-case run failed7 strict test-proxy permission checks because PROGRAM_PERMISSION was absent from its allowed list;only fixture changed for the final runs. All original reports and source snapshots preserved.',
        resourceMode='Serial192MiB heap/128MiB metaspace,1000MiB physical+commit and256MiB disk admission,no otherJava processes. Only completed owned validation directories NTFS-compressed;persisted before/after byte hashes and sizes unchanged. No deletion;free-space changes not attributed solely to compression.',
        scope='Explicit signed PROGRAM clone to private typed editor store,current signature/read+clone license,two command permissions,strict existing compiler. Typed v2 stores historical origin/compiler/dependency declarations;ordinary atomic CAS edits retain origin. Valid v1 bytes/schema/hash unchanged;both versions reject nonstring string-fields. Same64-file quota and256KiB cap;no session replacement,execution,dependency resolution or live assets. Trust/permissions are snapshots;existing copies survive revocation. No server,candidate,acceptance or push.',
        inventoryExpectation=dict(defaultTests=1215, defaultSuites=121, allProfileTests=1273, allProfileSuites=125, fullCurrentRun=False)))
    write(out / 'manifest.json', {p.relative_to(out).as_posix(): dict(bytes=p.stat().st_size, sha256=sha(p.read_bytes()))
          for p in out.rglob('*') if p.is_file()})

manifest = read(out / 'manifest.json')
assert set(manifest) == {p.relative_to(out).as_posix() for p in out.rglob('*') if p.is_file() and p.name != 'manifest.json'}
for name, value in manifest.items():
    data = (out / name).read_bytes(); assert len(data) == value['bytes'] and sha(data) == value['sha256'], name
inputs = read(out / 'source-hashes.json'); assert len(inputs) == 358 and inputs == builder.build_input_hashes(root)
with zipfile.ZipFile(out / 'source.zip') as z:
    assert {name: sha(z.read(name)) for name in z.namelist()} == inputs
    if '--staged' in sys.argv:
        for name in inputs:
            staged = subprocess.check_output(['git', 'show', ':' + name])
            assert staged.replace(b'\r\n', b'\n') == z.read(name).replace(b'\r\n', b'\n'), name
for label in labels[:2]:
    with zipfile.ZipFile(out / label / 'source.zip') as z:
        assert {name: sha(z.read(name)) for name in z.namelist()} == read(out / label / 'source-hashes.json')
records = validate_runs(); summary = read(out / 'summary.json')
assert [list(case) for case in sorted(records['verified-21']['cases'] - baseline)] == summary['newTestCases']
assert len(summary['newTestCases']) == 41
for name, value in summary['baselineReportArchives'].items(): assert sha((root / name).read_bytes()) == value
for label, data in read(out / 'dependencies.json').items():
    for name, value in data.items(): assert sha(Path(name).read_bytes()) == value, name
assert all(check['exitCode'] == 0 for check in read(out / 'checks.json'))
with zipfile.ZipFile(out / 'compression.zip') as z:
    results = [json.loads(z.read(name)) for name in z.namelist() if name.endswith('-result.json')]
    assert all(r['passed'] and r['noDeletion'] for r in results)
    assert sum(r['filesVerified'] for r in results) == summary['compressionFilesVerified']
print(json.dumps(dict(passed=True, files=len(manifest), sourceInputs=358, testsPerJdk=297, newTests=41, archivedOriginalReports=70)))
