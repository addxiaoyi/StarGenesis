from collections import Counter
from datetime import datetime, timezone
from pathlib import Path
import hashlib, json, shutil, subprocess, sys, xml.etree.ElementTree as ET, zipfile
sys.dont_write_bytecode = True
root = Path(__file__).resolve().parents[2]
work = Path(__file__).resolve().parent
sys.path.insert(0, str(root / 'scripts'))
import build_release_candidate as builder
read = lambda p: json.loads(p.read_text(encoding='utf-8-sig'))
sha = lambda p: hashlib.sha256(p.read_bytes()).hexdigest()
save = lambda p, v: p.write_text(json.dumps(v, indent=2) + '\n')
base = read(work / 'base.json')['baseCommit']
assert subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=root, text=True).strip() == base
matrix = read(work / 'matrix.json')
assert matrix['passed'] and matrix['sourceUnchanged'] and matrix['exactTestCasesMatchAcrossJdks'] and matrix['completeAllProfileSuiteSourceInventory']
inputs = builder.build_input_hashes(root, tuple(builder.PROFILES))
assert len(inputs) == 405
script_units = read(work / 'script-units/result.json')
assert script_units['passed'] and script_units['python']['tests'] == 90 and script_units['python']['skipped'] == 0
node_log = (work / 'script-units/node.log').read_text(encoding='utf-8')
for line in ('# tests 10', '# pass 10', '# fail 0', '# cancelled 0', '# skipped 0', '# todo 0'): assert line in node_log.splitlines()
out = root / 'docs/evidence/p11/unit-refresh-20261129'
out.mkdir(parents=True, exist_ok=False)
(out / '.gitattributes').write_text('* -text -whitespace\n')
for name in ('archive.py', 'verify.py', 'prepare.py', 'direct.py', 'resources.py', 'matrix.py', 'script_units.py',
             'base.json', 'inventory.json', 'baseline.json', 'runtime-21.json', 'runtime-25.json', 'matrix.json', 'admission.jsonl'):
    shutil.copy2(work / name, out / name)
dst = out / 'script-units'; dst.mkdir()
for name in ('result.json', 'python.log', 'node.log', 'boundaries.log'): shutil.copy2(work / 'script-units' / name, dst / name)

def zip_reports(destination, source):
    with zipfile.ZipFile(destination, 'x', zipfile.ZIP_DEFLATED) as z:
        for path in sorted(source.rglob('TEST-*.xml')): z.write(path, path.relative_to(source).as_posix())

baseline = Counter(tuple(c) for c in read(work / 'baseline.json')['cases'])
inventory = read(work / 'inventory.json')['testSourceInventory']
all_cases = {}
raw_reports = 0
for jdk in ('21', '25'):
    runtime = read(work / f'runtime-{jdk}.json')
    assert runtime['sourceInputs'] == inputs
    for name, digest in runtime['compiledOutputs'].items(): assert sha(Path(runtime['source']) / name) == digest
    for name, digest in runtime['dependencySha256'].items(): assert sha(Path(name)) == digest
    cases = Counter(); classes = set()
    for batch in matrix['batches']:
        if batch['jdk'] != jdk: continue
        src = root / batch['source']
        result = read(src / 'result.json')
        assert result['passed'] and result['exitCode'] == 0 and result['sourceUnchanged']
        assert read(src / 'source-hashes.json') == inputs
        if batch['label'].startswith('factory-final-'):
            # Original source/compiled/log/8 XML artifacts are already committed under P6.
            archive = root / f'docs/evidence/p6/storage-admission/final-{jdk}/reports.zip'
            with zipfile.ZipFile(archive) as z: suites = [ET.fromstring(z.read(n)) for n in z.namelist()]
        else:
            assert result['compiledOutputsUnchanged'] and result['dependenciesUnchanged'] and not result['resourceGuard']['aborted']
            dst = out / batch['label']; dst.mkdir()
            for name in ('result.json', 'source-hashes.json', 'junit.log'): shutil.copy2(src / name, dst / name)
            zip_reports(dst / 'raw-reports.zip', src / 'raw-reports')
            zip_reports(dst / 'reports.zip', src / 'reports')
            suites = [ET.parse(p).getroot() for p in sorted((src / 'reports').glob('TEST-*.xml'))]
        assert {s.get('name') for s in suites} == set(batch['classNames'])
        totals = {k:sum(int(s.get(k, '0')) for s in suites) for k in ('tests', 'failures', 'errors', 'skipped')}
        assert totals == result['tests'] == batch['tests']
        assert not classes.intersection(batch['classNames']); classes.update(batch['classNames'])
        cases.update((c.get('classname'), c.get('name')) for s in suites for c in s.findall('testcase'))
        raw_reports += batch['originalReports']
    assert classes == set(inventory) and len(classes) == 134 and sum(cases.values()) == 1568
    assert baseline <= cases and sum((cases - baseline).values()) == 131 and all(n == 1 for n in cases.values())
    all_cases[jdk] = cases
assert all_cases['21'] == all_cases['25'] and raw_reports == 66
capacity_rows = {}
for jdk in ('21', '25'):
    rows = [line.decode('ascii') for line in (work / f'java{jdk}-paper-root/junit.log').read_bytes().splitlines()
            if line.startswith(b'P1 default capacity:')]
    assert len(rows) == len(set(rows)) == 99
    capacity_rows[jdk] = sorted(rows)
assert capacity_rows['21'] == capacity_rows['25']
save(out / 'capacity-measurements.json', capacity_rows)
added_by_class = dict(sorted(Counter(c[0] for c in (all_cases['21'] - baseline).elements()).items()))
assert added_by_class == {
    'dev.stargenesis.paper.LabDefaultCapacityTest': 99,
    'dev.stargenesis.paper.communication.RadioJournalCapacityTest': 3,
    'dev.stargenesis.paper.design.DesignCommandRuntimeTest': 1,
    'dev.stargenesis.paper.factory.FactoryStorageAdmissionTest': 12,
    'dev.stargenesis.paper.integration.CatalogCommandAuthorizationTest': 6,
    'dev.stargenesis.paper.integration.RecipeCatalogControllerTest': 3,
    'dev.stargenesis.paper.lab.LabCapacityAdmissionTest': 7,
}
default_cases = Counter({case:n for case,n in all_cases['21'].items() if case[0].split('.')[2] not in ('cookery', 'craftengine', 'helstera')})
default_classes = {c[0] for c in default_cases}
assert sum(default_cases.values()) == 1451 and len(default_classes) == 129
for index, command in enumerate(([sys.executable, 'scripts/check_boundaries.py'], ['git', 'diff', '--check'])):
    result = subprocess.run(command, cwd=root, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    (out / f'check-{index}.log').write_bytes(result.stdout)
    assert result.returncode == 0
summary = dict(baseCommit=base, recordedAt=datetime.now(timezone.utc).isoformat(), sourceInputs=405,
    testsPerJdk=1568, classesPerJdk=134, defaultSubsetTests=1451, defaultSubsetClasses=129,
    previousCompleteCasesPreserved=1437, additionalCases=131, newlyExecutedCasesPerJdk=1500, reusedCurrentCasesPerJdk=68,
    additionalCasesByClass=added_by_class,
    compiledFilesPerJdk={'21':754,'25':754}, dependencyJars=73, newSerialBatchesPerJdk=25,
    originalReports=66, newlyArchivedOriginalReports=50, normalizedReports=268,
    pythonTests=90, nodeTests=10,
    p1DefaultCapacityRowsPerJdk=99, p1DefaultMeasurementsMatchAcrossJdks=True,
    limits=[
        'Current source405inputs match both fresh eight-module P6 Maven compilations atdba512d. Reuse their68cases/8classes perJDK;run remaining1500cases/126classes in25serialJUnitConsole processes perJDK. Every current Surefire-style testsourceclass has a compiledclass and is covered exactlyonce. JDK21/25 caseidentities agree and preserve all1437previous completecases plus131added since98304ab.',
        'All134classes acrossfive default andthree optional modules are covered. Default1451/129 is a classsubset of the allprofile runtime,not a separate five-module-only Maven run. This is completeunit coverage on independently compiled JDK21/25 release21 classes,not one alltests Maven verify/package lifecycle,artifact reproducibility or runtimeacceptance.',
        'P6 source/compiled ZIPs,compilerlogs and original16Surefire XML remain at their committed evidencepaths;runtime metadata records each SHA. Previous fullMaven dependency metadata supplies missing classpath artifacts only after every current owningPOM and cachedJAR hash is verified.73JARs perruntime include JUnitConsole;embeddedJUnit byteequality checked. Original50JUnit XML plus268perclass reports are linked/archived without removing failures from prior work.',
        'Atmost8classes pernewJVM;160MiBheap,96MiBmetaspace,24MiBcodecache,512KiBstack,SerialGC,2CPU. Admissionrequires3stable samples with1000MiBphysical/commit,zerootherJava,1024MiBdisk;0.25sec guardstops onlyownedtree below384MiBmemory/128MiBdisk or1200seconds. No otherprocess modified and no historicalcleanup/compression.',
        'Python90 andNode10scriptunits pass with no failures/skips;Node uses128MiBheap andserialfiles. Module boundary checkpasses. These are scriptunitchecks,not executions of their realserver/provider/candidate/production flows.',
        'Read-only P5capacity review found EcologyReplay retains bounded inputs andtwo64character hashes perframe,not eventpayloadhistory. Existing maximumInputEnvelopeFitsFourMiBAndStillRequiresValidReplayCommitments covers1536frames withthree maximum fixedspecies programupdates and rejects forged replaycommitments. BothJDKs rerun it aspartof thismatrix;noadditionalP5codechange made.',
        'No productioncode change inthisbatch. P0-P11 actual acceptance,serverload,humanplayers,realprovider/trustroot andformalrelease remain deferred;no push,candidatebuildorpackage.'
    ])
save(out / 'summary.json', summary)
manifest = {p.relative_to(out).as_posix():dict(bytes=p.stat().st_size,sha256=sha(p)) for p in sorted(out.rglob('*')) if p.is_file()}
save(out / 'manifest.json', manifest)
print(json.dumps(dict(files=len(manifest), testsPerJdk=1568, classes=134, originalReports=66, pythonTests=90, nodeTests=10)))
