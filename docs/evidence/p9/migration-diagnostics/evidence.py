from collections import Counter
from datetime import datetime, timezone
from pathlib import Path
import hashlib, json, os, shutil, subprocess, sys, zipfile
import xml.etree.ElementTree as ET

root = Path.cwd()
work = root / '.work/settlement-migration-diagnostics'
out = root / 'docs/evidence/p9/migration-diagnostics'
sys.path.insert(0, str(root / 'scripts'))
import build_release_candidate as builder
def read(path): return json.loads(path.read_text(encoding='utf-8-sig'))
def sha(data): return hashlib.sha256(data).hexdigest()
def write(path, value): path.write_text(json.dumps(value, indent=2, ensure_ascii=False) + '\n', encoding='utf-8')
def cases(suite): return Counter((case.get('classname'), case.get('name')) for case in suite.findall('testcase'))
def norm(path): return os.path.normcase(os.path.normpath(path))
def read_reports(path, failures):
    seen = Counter(); failed = []; jars = set(); versions = set()
    with zipfile.ZipFile(path) as archive:
        assert len(archive.namelist()) == 25
        totals = dict(tests=0, failures=0, errors=0, skipped=0)
        for name in archive.namelist():
            suite = ET.fromstring(archive.read(name)); seen.update(cases(suite))
            for key in totals: totals[key] += int(suite.get(key, '0'))
            failed.extend((case.get('classname'), case.get('name')) for case in suite.findall('testcase') if case.find('failure') is not None)
            props = {prop.get('name'): prop.get('value') for prop in suite.find('properties')}
            jars.update(name for name in props['surefire.test.class.path'].split(';') if name.endswith('.jar'))
            versions.add(props['java.specification.version'])
        assert totals == dict(tests=311, failures=failures, errors=0, skipped=0) and sum(seen.values()) == 311
    return seen, failed, jars, versions

if '--verify' not in sys.argv:
    base = read(work / 'base.json')['baseCommit']
    assert subprocess.check_output(['git','rev-parse','HEAD'],text=True).strip() == base
    inputs = read(work / 'final-21/source-hashes.json')
    assert len(inputs) == 334 and inputs == read(work / 'final-25/source-hashes.json') == builder.build_input_hashes(root)
    baseline_inputs = read(root / 'docs/evidence/p9/binding-migration/source-hashes.json')
    changed = {name: value for name, value in inputs.items() if baseline_inputs.get(name) != value}
    assert len(changed) == 8 and len(inputs.keys() - baseline_inputs.keys()) == 1 and not baseline_inputs.keys() - inputs.keys()
    initial_inputs = read(work / 'focused-21/source-hashes.json')
    assert set(initial_inputs) == set(inputs)
    assert [name for name in inputs if initial_inputs[name] != inputs[name]] == [
        'stargenesis-paper/src/test/java/dev/stargenesis/paper/settlement/SettlementControllerTest.java']
    out.mkdir(parents=True, exist_ok=False)
    (out / '.gitattributes').write_text('* -text -whitespace\n')
    dependencies = {}; observed = {}; initial_failures = []
    known = read(root / 'docs/evidence/p9/binding-migration/dependencies.json')['checkedAfterRuns']['21']
    known = {norm(name): value for name, value in known.items()}
    for label in ('focused-21', 'final-21', 'final-25'):
        source = work / label; target = out / label; target.mkdir()
        result = read(source / 'result.json'); expected = initial_inputs if label == 'focused-21' else inputs
        builder.verify_build_inputs(source / 'source', (), expected)
        assert result['sourceUnchanged'] and result['reports'] == 25
        assert result['passed'] == (label != 'focused-21') and result['exitCode'] == (1 if label == 'focused-21' else 0)
        for name in ('result.json','maven.log','source-hashes.json'): shutil.copy2(source / name, target / name)
        with zipfile.ZipFile(target / 'reports.zip','x',zipfile.ZIP_DEFLATED) as archive:
            for path in sorted((source / 'reports').rglob('TEST-*.xml')): archive.write(path,path.relative_to(source/'reports').as_posix())
        seen, failures, jars, versions = read_reports(target / 'reports.zip', 1 if label == 'focused-21' else 0)
        assert versions == {label[-2:]}
        observed[label] = seen
        current = {name:sha(Path(name).read_bytes()) for name in sorted(jars)}
        assert all(known[norm(name)] == value for name,value in current.items())
        dependencies[label] = current
        if failures: initial_failures = failures
    assert observed['focused-21'] == observed['final-21'] == observed['final-25']
    assert dependencies['focused-21'] == dependencies['final-21'] == dependencies['final-25']
    assert initial_failures == [('dev.stargenesis.paper.settlement.SettlementControllerTest',
                                'defaultDisabledReviewPreservesDiagnosticRoutingAndSeparatePermissions')]
    baseline = Counter(); baseline_path = root / 'docs/evidence/p9/binding-migration/focused-21/reports.zip'
    with zipfile.ZipFile(baseline_path) as archive:
        for name in archive.namelist(): baseline.update(cases(ET.fromstring(archive.read(name))))
    assert sum(baseline.values()) == 297 and not baseline - observed['final-21']
    added = observed['final-21'] - baseline; assert sum(added.values()) == 14
    for filename, source, hashes in [('source.zip', root, inputs), ('initial-source.zip', work/'focused-21/source', initial_inputs)]:
        with zipfile.ZipFile(out / filename,'x',zipfile.ZIP_DEFLATED) as archive:
            for name in hashes: archive.write(source / name,name)
    write(out / 'source-hashes.json', inputs); write(out / 'dependencies.json', dependencies)
    checks = []
    for cmd in ([str(root/'.work/python-3.12.10/python.exe'),'scripts/check_boundaries.py'],['git','diff','--check']):
        result = subprocess.run(cmd,text=True,capture_output=True)
        checks.append(dict(command=cmd,exitCode=result.returncode,stdout=result.stdout,stderr=result.stderr)); assert result.returncode == 0
    write(out/'checks.json', checks)
    for name in ('base.json','validate.py','run_when_available.py','admission.jsonl','evidence.py'): shutil.copy2(work/name,out/name)
    write(out/'summary.json',dict(recordedAt=datetime.now(timezone.utc).isoformat(),baseCommit=base,
        testsPerJdk=311,suitesPerJdk=25,newTests=14,previousCasesPreserved=297,sourceInputs=334,changedInputs=changed,
        archivedOriginalReports=75,newTestCases=[list(case) for case in sorted(added)],initialFailures=initial_failures,
        baselineReports=dict(path=baseline_path.relative_to(root).as_posix(),sha256=sha(baseline_path.read_bytes())),
        dependencyJarsCheckedAfterRuns=len(dependencies['final-21']),
        validationMode='Each finalJDK independently compiled five base modules from identical334 inputs and passed311 cases. InitialJava21 also ran311 cases;only old completion-list expectation failed. Same production bytes before/after;updated facade test also checks read-only routing with reviews disabled. No original-runtime failure claimed.',
        resourceMode='Serial192MiB heap/128MiB metaspace;1000MiB physical+commit,256MiB disk,no otherJava admission. All three runs completed;no new cleanup/compression.',
        scope='Read-only migration audit command and coherent inspection,strict Bukkit/thread proxies and realfiles. No migration execution,trust policy/provider registration,actual server,optional suites,candidate,acceptance or push.',
        inventoryExpectation=dict(defaultTests=1026,defaultSuites=113,allProfileTests=1084,allProfileSuites=117,fullCurrentRun=False)))
    write(out/'manifest.json',{path.relative_to(out).as_posix():dict(bytes=path.stat().st_size,sha256=sha(path.read_bytes()))
                              for path in out.rglob('*') if path.is_file()})

manifest = read(out/'manifest.json')
assert set(manifest) == {p.relative_to(out).as_posix() for p in out.rglob('*') if p.is_file() and p.name != 'manifest.json'}
for name,record in manifest.items():
    data=(out/name).read_bytes();assert len(data)==record['bytes'] and sha(data)==record['sha256'], name
inputs=read(out/'source-hashes.json');assert len(inputs)==334 and inputs==builder.build_input_hashes(root)
with zipfile.ZipFile(out/'source.zip') as archive:
    assert {name:sha(archive.read(name)) for name in archive.namelist()}==inputs
    if '--staged' in sys.argv:
        for name in inputs:
            staged=subprocess.check_output(['git','show',':'+name])
            assert staged.replace(b'\r\n',b'\n')==archive.read(name).replace(b'\r\n',b'\n'), name
with zipfile.ZipFile(out/'initial-source.zip') as archive:
    assert {name:sha(archive.read(name)) for name in archive.namelist()}==read(out/'focused-21/source-hashes.json')
summary=read(out/'summary.json');baseline=Counter();info=summary['baselineReports']
assert sha((root/info['path']).read_bytes())==info['sha256']
with zipfile.ZipFile(root/info['path']) as archive:
    for name in archive.namelist():baseline.update(cases(ET.fromstring(archive.read(name))))
seen={}
for label in ('focused-21','final-21','final-25'):
    seen[label],failed,_,versions=read_reports(out/label/'reports.zip',1 if label=='focused-21' else 0)
    assert versions=={label[-2:]} and not baseline-seen[label]
    assert [list(case) for case in sorted(seen[label]-baseline)]==summary['newTestCases']
    assert [list(case) for case in failed]==(summary['initialFailures'] if label=='focused-21' else [])
assert seen['focused-21']==seen['final-21']==seen['final-25']
for name,value in read(out/'dependencies.json')['final-21'].items():assert sha(Path(name).read_bytes())==value
assert all(check['exitCode']==0 for check in read(out/'checks.json'))
print(json.dumps(dict(passed=True,files=len(manifest),testsPerJdk=311,newTests=14,sourceInputs=334)))
