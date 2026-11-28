from pathlib import Path
from collections import Counter
import hashlib,json,re,subprocess,sys,xml.etree.ElementTree as ET,zipfile

root=next(p for p in Path(__file__).resolve().parents if (p/'scripts/build_release_candidate.py').is_file())
out=root/'docs/evidence/p10/catalog-command-access'
read=lambda p:json.loads(p.read_text(encoding='utf-8-sig'))
sha=lambda b:hashlib.sha256(b).hexdigest()
def suites(path):
    with zipfile.ZipFile(path) as z:
        assert len(z.namelist())==len(set(z.namelist()))
        return [ET.fromstring(z.read(n)) for n in z.namelist()]
def cases(ss):return Counter((c.get('classname'),c.get('name')) for s in ss for c in s.findall('testcase'))
def totals(ss):return {k:sum(int(s.get(k,'0')) for s in ss) for k in ('tests','failures','errors','skipped')}
manifest=read(out/'manifest.json');summary=read(out/'summary.json');matrix=read(out/'matrix.json')
assert {p.relative_to(out).as_posix() for p in out.rglob('*') if p.is_file()}==set(manifest)|{'manifest.json'}
for name,v in manifest.items():
    data=(out/name).read_bytes();assert len(data)==v['bytes'] and sha(data)==v['sha256']
    if '--staged' in sys.argv:assert subprocess.check_output(['git','show',':'+(out/name).relative_to(root).as_posix()],cwd=root)==data
if '--staged' in sys.argv:assert subprocess.check_output(['git','show',':'+(out/'manifest.json').relative_to(root).as_posix()],cwd=root)==(out/'manifest.json').read_bytes()
inputs=read(out/'final-21/source-hashes.json')
assert inputs==read(out/'final-25/source-hashes.json') and len(inputs)==398
assert all(inputs[name]==digest for name,digest in summary['sourceSha256'].items())
with zipfile.ZipFile(out/'parent-changed-source.zip') as z:
    for name in z.namelist():
        assert z.read(name)==subprocess.check_output(['git','show',summary['baseCommit']+':'+name],cwd=root)
for name,digest in inputs.items():
    assert sha((root/name).read_bytes())==digest
    if '--staged' in sys.argv:assert subprocess.check_output(['git','show',':'+name],cwd=root).replace(b'\r\n',b'\n')==(root/name).read_bytes().replace(b'\r\n',b'\n')
inventory={}
for name in inputs:
    p=Path(name)
    if '/src/test/java/' in name and p.suffix=='.java' and (p.stem.startswith('Test') or p.stem.endswith(('Test','Tests','TestCase'))):
        package=re.search(r'^package\s+([^;]+);',(root/name).read_text(encoding='utf-8'),re.M).group(1)
        inventory[package+'.'+p.stem]=name
assert inventory==matrix['testSourceInventory']==read(out/'inventory.json')['testSourceInventory'] and len(inventory)==130
baseline=read(out/'baseline.json');previous=Counter(tuple(c) for c in baseline['cases'])
assert sum(previous.values())==1389 and len({c[0] for c in previous})==129
reconstructed=Counter()
for name,digest in baseline['archives'].items():
    path=root/name;assert sha(path.read_bytes())==digest
    ss=suites(path)
    if 'projection-controller' in name:ss=[s for s in ss if s.get('name').startswith(('dev.stargenesis.helstera.','dev.stargenesis.craftengine.','dev.stargenesis.cookery.'))]
    reconstructed.update(cases(ss))
assert reconstructed==previous
negative=out/'negative-21';n=read(negative/'result.json');ss=suites(negative/'reports.zip')
assert not n['passed'] and n['exitCode']==1 and totals(ss)==n['tests']==dict(tests=6,failures=6,errors=0,skipped=0)
assert len(ss)==3 and all(c.find('failure') is not None for s in ss for c in s.findall('testcase'))
assert n['sourceUnchanged'] and n['dependenciesUnchanged'] and n['noJvmDiagnostics'] and not n['resourceGuard']['aborted']
with zipfile.ZipFile(negative/'source.zip') as z:
    for name in z.namelist():
        if '/src/main/' in name or name.endswith('pom.xml'):
            assert z.read(name).replace(b'\r\n',b'\n')==subprocess.check_output(['git','show',summary['baseCommit']+':'+name],cwd=root).replace(b'\r\n',b'\n')
raw=3;class_reports=3;observed={};runtimes={}
failed=out/'java21-gameplay';interrupted=read(out/'interrupted-gameplay.json');r=read(failed/'result.json')
assert interrupted['resultSha256']==sha((failed/'result.json').read_bytes()) and interrupted['rawXmlFiles']==0
assert r['resourceGuard']['aborted'] and r['resourceGuard']['stopExitCode']==0 and r['exitCode']==1 and not r['passed']
assert r['diskObservation']['minimumFreeDiskMiB']<128 and r['resourceGuard']['minimumPhysicalMiB']>=256 and r['resourceGuard']['minimumCommitMiB']>=256
assert read(failed/'source-hashes.json')==inputs and r['compiledRuntimeSha256']==sha((out/'runtime-21.json').read_bytes())
assert str(r['resourceGuard']['initialPid']) in (failed/'junit.log').read_text(encoding='utf-8')
failed=out/'java25-operations';interrupted=read(out/'interrupted-operations.json');r=read(failed/'result.json')
assert interrupted['resultSha256']==sha((failed/'result.json').read_bytes()) and interrupted['rawXmlFiles']==0
assert interrupted['sourceUnchanged'] and interrupted['compiledOutputsUnchanged'] and interrupted['dependenciesUnchanged']
assert r['resourceGuard']['aborted'] and r['resourceGuard']['stopExitCode']==0 and r['exitCode']==1 and not r['passed']
assert r['resourceGuard']['minimumPhysicalMiB']==382<r['resourceGuard']['minimumAvailableMiB']==384
assert r['resourceGuard']['minimumCommitMiB']==453 and r['diskObservation']['minimumFreeDiskMiB']>=128
assert read(failed/'source-hashes.json')==inputs and r['compiledRuntimeSha256']==sha((out/'runtime-25.json').read_bytes())
assert str(r['resourceGuard']['initialPid']) in (failed/'junit.log').read_text(encoding='utf-8')
split_labels={'java25-operations-'+part for part in ('design','runtime','settlement','trust-lifecycle','trust-history')}
assert {row['label'] for row in matrix['batches'] if row['label'].startswith('java25-operations-')}==split_labels
assert len(matrix['batches'])==14
for label in ('negative-21','final-21','final-25'):
    folder=out/label;r=read(folder/'result.json')
    for archive,record in (('source.zip','source-hashes.json'),('compiled.zip','compiled-hashes.json')):
        expected=read(folder/record)
        with zipfile.ZipFile(folder/archive) as z:assert len(z.namelist())==len(expected) and {name:sha(z.read(name)) for name in z.namelist()}==expected
    for name,digest in read(folder/'test-dependencies.json').items():assert sha(Path(name).read_bytes())==digest
    provider=read(folder/'provider-dependencies.json')
    for name,digest in provider['artifacts'].items():assert sha(Path(name).read_bytes())==digest
    for category in ('locks','historicalPreparationEvidence'):
        for name,digest in provider[category].items():assert sha((root/name).read_bytes())==digest
for jdk in ('21','25'):
    seen=Counter();classes=set();runtime=read(out/f'runtime-{jdk}.json');runtimes[jdk]=runtime
    assert runtime['sourceInputs']==inputs
    assert runtime['compiledOutputs']==read(out/f'final-{jdk}/compiled-hashes.json')
    assert len(runtime['compiledOutputs'])==summary['compiledFilesPerJdk'][jdk]
    assert runtime['compilerLogSha256']==sha((out/f'final-{jdk}/maven.log').read_bytes())
    assert runtime['focusedResultSha256']==sha((out/f'final-{jdk}/result.json').read_bytes())
    for name,digest in runtime['dependencySha256'].items():assert sha(Path(name).read_bytes())==digest
    for name,digest in runtime['unchangedPomSha256'].items():assert inputs[name]==digest
    assert runtime['historicalCoreMetadataSha256']==sha((out/'historical-core-runtime.json').read_bytes())
    old=read(out/'historical-core-runtime.json')
    assert runtime['additionalCoreTestDependencies']==old['additionalCoreTestDependencies']
    assert sha(Path(runtime['consoleJar']).read_bytes())==read(out/'junit-console-download.json')['sha256']
    for name,digest in old['sourceInputs'].items():
        if name.endswith('pom.xml'):assert inputs[name]==digest
    with zipfile.ZipFile(out/f'final-{jdk}/reports.zip') as z:
        prefix=f'.work/catalog-command-access/final-{jdk}/reports/'
        for name,digest in runtime['mavenClasspathOrigins'].items():
            assert name.startswith(prefix) and sha(z.read(name[len(prefix):]))==digest
            properties={p.get('name'):p.get('value') for p in ET.fromstring(z.read(name[len(prefix):])).find('properties')}
            for name in properties['surefire.test.class.path'].split(';'):
                if name and Path(name).is_file():assert name in runtime['dependencySha256']
    with zipfile.ZipFile(runtime['consoleJar']) as console:
        for row in runtime['embeddedJunitClassEquality']:
            count=0
            with zipfile.ZipFile(row['jar']) as original:
                for name in original.namelist():
                    if name.endswith('.class') and not name.endswith('module-info.class'):
                        assert original.read(name)==console.read(name);count+=1
            assert count==row['classFilesIdentical']
    for row in matrix['batches']:
        if row['jdk']!=jdk:continue
        folder=out/row['label'];r=read(folder/'result.json');ss=suites(folder/'reports.zip')
        assert r['passed'] and r['exitCode']==0 and r['sourceUnchanged'] and r['dependenciesUnchanged'] and not r['resourceGuard']['aborted']
        admission=r['admission'];guard=r['resourceGuard']
        assert min(admission['physicalMiB'],admission['commitMiB'])>=admission['minimumMiB']
        assert admission['diskMiB']>=admission['minimumDiskMiB']
        assert min(guard['minimumPhysicalMiB'],guard['minimumCommitMiB'])>=guard['minimumAvailableMiB']
        if 'stableSamples' in admission:
            assert admission['stableSamples']>=admission['requiredStableSamples']==3 and guard['minimumAvailableMiB']==384
            assert admission['otherJavaProcesses']==len(admission['otherJava'])<=1 and admission['minimumDiskMiB']==1024
            if admission['otherJavaProcesses']:
                other=admission['otherJava'][0]
                assert admission['minimumMiB']==(1000 if admission.get('smallBatch') else 1100) and 0<other['maxHeapMiB']<=128 and other['workingSetMiB']<=320
                assert other['serialGC'] and 0<other['activeProcessors']<=2
            else:assert admission['minimumMiB']==900
            if admission.get('smallBatch'):
                assert row['label'] in split_labels
                assert {'-Xmx96m','-XX:MaxMetaspaceSize=80m','-XX:ReservedCodeCacheSize=16m','-XX:ActiveProcessorCount=1'}<=set(r['javaOpts'])
        else:assert admission['otherJavaProcesses']==0
        assert read(folder/'source-hashes.json')==inputs and totals(ss)==r['tests']==row['tests']
        assert len(ss)==r['reports']==row['reports'] and {s.get('name') for s in ss}==set(row['classNames'])
        assert not classes.intersection(row['classNames']);classes.update(row['classNames']);seen.update(cases(ss));class_reports+=len(ss)
        if row['label'].startswith('final-'):
            assert r['noJvmDiagnostics'] and r['tests']==dict(tests=221,failures=0,errors=0,skipped=0) and len(ss)==16
            raw+=len(ss)
        else:
            original=suites(folder/'raw-reports.zip');assert len(original)==r['rawReports']==1
            for s in original:
                for c in s.findall('testcase'):
                    if c.get('name').endswith('()'):c.set('name',c.get('name')[:-2])
            assert cases(original)==cases(ss) and totals(original)==totals(ss)
            assert r['compiledOutputsUnchanged'] and r['compiledRuntimeSha256']==sha((out/f'runtime-{jdk}.json').read_bytes())
            assert r['command'][r['command'].index('-cp')+1]==';'.join([runtime['consoleJar'],*runtime['classpath']])
            raw+=len(original)
    assert classes==set(inventory) and sum(seen.values())==1437 and all(n==1 for n in seen.values())
    assert previous<=seen and sum((seen-previous).values())==48
    assert all(c[0].startswith('dev.stargenesis.paper.integration.') for c in seen-previous)
    observed[jdk]=seen
assert observed['21']==observed['25'] and matrix['passed'] and matrix['sourceUnchanged']
assert raw==summary['originalReports']==47 and class_reports==summary['classReports']==263
assert summary['testsPerJdk']==1437 and summary['newTests']==48 and summary['previousCasesPreserved']==1389
print(json.dumps(dict(passed=True,files=len(manifest),testsPerJdk=1437,classes=130,sourceInputs=398,originalReports=47)))
