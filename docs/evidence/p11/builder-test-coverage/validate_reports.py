from pathlib import Path
from collections import Counter
import hashlib, json, shutil, sys, xml.etree.ElementTree as ET, zipfile
sys.dont_write_bytecode = True
root = Path(__file__).resolve().parents[2]
work = Path(__file__).resolve().parent
sys.path.insert(0, str(root / 'scripts'))
import build_release_candidate as builder
read = lambda p: json.loads(p.read_text(encoding='utf-8-sig'))
sha = lambda data: hashlib.sha256(data).hexdigest()
prior = root / 'docs/evidence/p11/unit-refresh-20261129'
matrix = read(prior / 'matrix.json')
inventory = read(prior / 'inventory.json')['testSourceInventory']
modules = builder.selected_modules(tuple(builder.PROFILES))
results = {}
for jdk in ('21', '25'):
    destination = work / ('reports-' + jdk)
    destination.mkdir()
    runtime = read(prior / f'runtime-{jdk}.json')
    source = root / f'docs/evidence/p6/storage-admission/final-{jdk}/source.zip'
    provenance = {source.relative_to(root).as_posix(): sha(source.read_bytes())}
    with zipfile.ZipFile(source) as z:
        for name in inventory.values():
            data = z.read(name)
            assert sha(data) == runtime['sourceInputs'][name]
            assert data == (root / name).read_bytes()
            target = destination / name
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(data)
    report_hashes = {}
    seen = Counter()
    for batch in matrix['batches']:
        if batch['jdk'] != jdk: continue
        archive = (root / f'docs/evidence/p6/storage-admission/final-{jdk}/reports.zip') if batch['label'].startswith('factory-final-') else (prior / batch['label'] / 'reports.zip')
        provenance[archive.relative_to(root).as_posix()] = sha(archive.read_bytes())
        with zipfile.ZipFile(archive) as z:
            for name in z.namelist():
                data = z.read(name)
                suite = ET.fromstring(data); class_name = suite.get('name')
                module = inventory[class_name].split('/')[0]
                relative = module + '/target/surefire-reports/TEST-' + class_name + '.xml'
                target = destination / relative
                assert not target.exists()
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_bytes(data)
                report_hashes[relative] = sha(data)
                seen.update((c.get('classname'), c.get('name')) for c in suite.findall('testcase'))
    all_profiles = builder.test_totals(destination, modules)
    defaults = builder.test_totals(destination, builder.MODULES)
    assert all_profiles == dict(reports=134, tests=1568, failures=0, errors=0, skipped=0)
    assert defaults == dict(reports=129, tests=1451, failures=0, errors=0, skipped=0)
    target = destination / next(name for name in report_hashes if 'FactoryServiceTest' in name)
    original = target.read_bytes()
    renamed = target.with_suffix('.withheld')
    target.rename(renamed)
    rejected = False
    try:
        try: builder.test_totals(destination, modules)
        except RuntimeError as error:
            assert 'unexecuted test classes' in str(error)
            rejected = True
    finally: renamed.rename(target)
    assert rejected and target.read_bytes() == original
    # These are actual existing reports checked by the changed parser, not new JVM executions.
    results[jdk] = dict(allProfiles=all_profiles, defaultSubset=defaults, withheldRealClassRejected=rejected,
        sourceArchives=provenance, copiedReports=report_hashes, cases=sorted(seen.elements()),
        scope='Current Java tests unchanged;revalidate exact archived JDK reports without rerunning Java/Maven.')
assert results['21']['cases'] == results['25']['cases']
(work / 'real-report-validation.json').write_text(json.dumps(dict(passed=True, java=results), indent=2) + '\n')
print(json.dumps(dict(passed=True, testsPerJdk=1568, classes=134, defaultSubsetTests=1451, realReportDeletionRejectedOnBothJdks=True)))
