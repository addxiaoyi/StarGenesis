from collections import Counter
from pathlib import Path
import gzip,hashlib,json,re,subprocess,sys,xml.etree.ElementTree as ET,zipfile

root=next(p for p in Path(__file__).resolve().parents if (p/'pom.xml').is_file() and (p/'scripts/build_release_candidate.py').is_file())
out=root/'docs/evidence/p10/projection-lifecycle'
def read(p):return json.loads(p.read_text(encoding='utf-8-sig'))
def sha(b):return hashlib.sha256(b).hexdigest()
def cases(s):return Counter((c.get('classname'),c.get('name')) for c in s.findall('testcase'))
def suites(path):
    with zipfile.ZipFile(path) as z:
        assert len(z.namelist())==len(set(z.namelist()))
        return [ET.fromstring(z.read(n)) for n in z.namelist()]
manifest=read(out/'manifest.json');summary=read(out/'summary.json')
assert {p.relative_to(out).as_posix() for p in out.rglob('*') if p.is_file()}==set(manifest)|{'manifest.json'}
for name,value in manifest.items():
    data=(out/name).read_bytes();assert len(data)==value['bytes'] and sha(data)==value['sha256']
    if '--staged' in sys.argv:assert subprocess.check_output(['git','show',':'+(out/name).relative_to(root).as_posix()],cwd=root)==data
if '--staged' in sys.argv:assert subprocess.check_output(['git','show',':'+(out/'manifest.json').relative_to(root).as_posix()],cwd=root)==(out/'manifest.json').read_bytes()
inputs=read(out/'final-21/source-hashes.json')
assert inputs==read(out/'final-25/source-hashes.json') and len(inputs)==395
assert all(sha((root/n).read_bytes())==v for n,v in inputs.items())
if '--staged' in sys.argv:
    for n in inputs:
        assert subprocess.check_output(['git','show',':'+n],cwd=root).replace(b'\r\n',b'\n')==(root/n).read_bytes().replace(b'\r\n',b'\n')
inventory={}
for n in inputs:
    p=Path(n)
    if '/src/test/java/' in n and p.suffix=='.java' and (p.stem.startswith('Test') or p.stem.endswith(('Test','Tests','TestCase'))):
        package=re.search(r'^package\s+([^;]+);',(root/n).read_text(encoding='utf-8'),re.M).group(1)
        inventory[package+'.'+p.stem]=n
assert inventory==summary['testSourceInventory'] and len(inventory)==128
baseline=Counter(tuple(c) for group in read(out/'selected-baseline.json').values() for c in group)
assert sum(baseline.values())==137
observed={};combined={};raw=0
for label in ('negative-21','final-21','final-25'):
    folder=out/label;r=read(folder/'result.json');ss=suites(folder/'reports.zip');raw+=len(ss)
    totals={k:sum(int(s.get(k,'0')) for s in ss) for k in ('tests','failures','errors','skipped')}
    assert totals==r['tests'] and len(ss)==r['reports']
    hashes=read(folder/'source-hashes.json');compiled=read(folder/'compiled-hashes.json')
    for archive_name,expected in (('source.zip',hashes),('compiled.zip',compiled)):
        with zipfile.ZipFile(folder/archive_name) as z:
            assert len(z.namelist())==len(set(z.namelist()))==len(expected)
            assert {n:sha(z.read(n)) for n in z.namelist()}==expected
    assert r['sourceUnchanged'] and r['dependenciesUnchanged'] and r['noJvmDiagnostics'] and not r['resourceGuard']['aborted']
    for n,v in read(folder/'test-dependencies.json').items():assert sha(Path(n).read_bytes())==v
    provider=read(folder/'provider-dependencies.json')
    for n,v in provider['artifacts'].items():assert sha(Path(n).read_bytes())==v
    for category in ('locks','historicalPreparationEvidence'):
        for n,v in provider[category].items():assert sha((root/n).read_bytes())==v
    seen=Counter(c for s in ss for c in cases(s).elements())
    if label=='negative-21':
        assert set(hashes)==set(inputs)
        assert {n for n in inputs if hashes[n]!=inputs[n]}=={'stargenesis-helstera/src/main/java/dev/stargenesis/helstera/HelsteraProjection.java'}
        assert not r['passed'] and r['exitCode']==1 and totals==dict(tests=7,failures=7,errors=0,skipped=0)
        assert all(c.find('failure') is not None and 'but nothing was thrown' in c.find('failure').get('message','') for s in ss for c in s.findall('testcase'))
        assert {c.get('name') for s in ss for c in s.findall('testcase')}==set(['managerReplacementDuringSpawnCleansOnlyTheCapturedManager', 'rootReplacementDuringSpawnRejectsEvenWithTheSameManagerAndRegistry', 'registryReplacementDuringSpawnRejectsEvenWithTheSameModel', 'modelReplacementDuringSpawnRejectsEvenWithMatchingMetadata', 'providerDisableDuringSpawnRejectsAndCleansTheReturnedHandle', 'rootReplacementBetweenFramesCannotReuseTheSameManager', 'managerReplacementDuringMovementStopsBeforeTheNextEntity'])
        with zipfile.ZipFile(out/'parent-changed-source.zip') as z:
            name='stargenesis-helstera/src/main/java/dev/stargenesis/helstera/HelsteraProjection.java'
            with zipfile.ZipFile(folder/'source.zip') as neg:
                assert z.read(name).replace(b'\r\n',b'\n')==neg.read(name).replace(b'\r\n',b'\n')
        continue
    jdk=label[-2:];observed[jdk]=seen
    assert r['passed'] and r['exitCode']==0 and totals==dict(tests=152,failures=0,errors=0,skipped=0) and len(ss)==14
    assert baseline<=seen and sum((seen-baseline).values())==15
    optional=Counter(c for s in ss if s.get('name').startswith(('dev.stargenesis.helstera.','dev.stargenesis.cookery.','dev.stargenesis.craftengine.')) for c in cases(s).elements())
    assert sum(optional.values())==96
    prior=Counter()
    for name,digest in summary['defaultReportArchives'][jdk].items():
        path=root/name;assert sha(path.read_bytes())==digest
        for s in suites(path):prior.update(cases(s))
    assert sum(prior.values())==1272 and not (prior & optional) and seen-optional<=prior
    combined[jdk]=prior+optional
    assert sum(combined[jdk].values())==1368 and {c[0] for c in combined[jdk]}==set(inventory)
    default=read(root/f'docs/evidence/p11/default-unit-refresh/runtime-{jdk}.json')['sourceInputs']
    assert len(default)==365 and all(inputs[n]==v for n,v in default.items())
assert raw==summary['archivedOriginalReports']==29 and observed['21']==observed['25'] and combined['21']==combined['25']
assert sorted(observed['21']-baseline)==[tuple(c) for c in summary['newTestCases']]
assert summary['combined']['testsPerJdk']==1368 and summary['combined']['suitesPerJdk']==128
with zipfile.ZipFile(out/'compression.zip') as z:
    checked=0
    for prefix in ('compression','compression-servers','compression-extra'):
        r=json.loads(z.read(prefix+'-result.json'))
        before=json.loads(gzip.decompress(z.read(prefix+'-before.json.gz')))
        after=json.loads(gzip.decompress(z.read(prefix+'-after.json.gz')))
        assert r['passed'] and r['noDeletion'] and before==after
        assert len(before)==r['filesVerified'];checked+=len(before)
    assert checked==summary['compressionFilesVerified']
print(json.dumps(dict(passed=True,files=len(manifest),testsPerJdk=152,combinedTestsPerJdk=1368,suites=128,sourceInputs=395)))
