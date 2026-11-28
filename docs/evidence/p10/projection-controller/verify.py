from collections import Counter
from pathlib import Path
import hashlib,json,re,subprocess,sys,xml.etree.ElementTree as ET,zipfile

root=next(p for p in Path(__file__).resolve().parents if (p/'pom.xml').is_file() and (p/'scripts/build_release_candidate.py').is_file())
out=root/'docs/evidence/p10/projection-controller'
def read(p):return json.loads(p.read_text(encoding='utf-8-sig'))
def sha(b):return hashlib.sha256(b).hexdigest()
def cases(s):return Counter((c.get('classname'),c.get('name')) for c in s.findall('testcase'))
def suites(path):
    with zipfile.ZipFile(path) as z:
        assert len(z.namelist())==len(set(z.namelist()))
        return [ET.fromstring(z.read(n)) for n in z.namelist()]
def legacy_code(text):
    text=text.replace('import org.bukkit.plugin.java.JavaPlugin;','import org.bukkit.plugin.java.JavaPlugin;\nimport org.bukkit.plugin.Plugin;')
    text=text.replace('private final JavaPlugin plugin;','private final Plugin plugin;').replace('private final HelsteraProjection projection;','private final EntityProjection projection;')
    constructor="""

    HelsteraProjectionController(Plugin plugin, EntityProjection projection, BukkitTask task) {
        this.plugin = java.util.Objects.requireNonNull(plugin);
        this.projection = java.util.Objects.requireNonNull(projection);
        this.task = java.util.Objects.requireNonNull(task);
    }"""
    text=text.replace('    private final BukkitTask task;','    private final BukkitTask task;'+constructor)
    return text.replace('private boolean handle(', 'boolean handle(').replace('private void tick()', 'void tick()')

manifest=read(out/'manifest.json');summary=read(out/'summary.json')
assert {p.relative_to(out).as_posix() for p in out.rglob('*') if p.is_file()}==set(manifest)|{'manifest.json'}
for name,value in manifest.items():
    data=(out/name).read_bytes();assert len(data)==value['bytes'] and sha(data)==value['sha256']
    if '--staged' in sys.argv:assert subprocess.check_output(['git','show',':'+(out/name).relative_to(root).as_posix()],cwd=root)==data
if '--staged' in sys.argv:assert subprocess.check_output(['git','show',':'+(out/'manifest.json').relative_to(root).as_posix()],cwd=root)==(out/'manifest.json').read_bytes()
inputs=read(out/'final-source-21/source-hashes.json')
assert inputs==read(out/'final-source-25/source-hashes.json') and len(inputs)==396
production='stargenesis-helstera/src/main/java/dev/stargenesis/helstera/HelsteraProjectionController.java'
test_source='stargenesis-helstera/src/test/java/dev/stargenesis/helstera/HelsteraProjectionControllerTest.java'
initial_inputs=read(out/'final-21/source-hashes.json')
assert {n for n in inputs if initial_inputs[n]!=inputs[n]}=={production,test_source}
initial_seen=None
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
assert inventory==summary['testSourceInventory'] and len(inventory)==129
baseline=Counter(tuple(c) for group in read(out/'selected-baseline.json').values() for c in group)
assert sum(baseline.values())==152
observed={};combined={};raw=0
for label in ('negative-21','final-21','final-25','final-retry-25','negative-preread-25','final-source-21','final-source-25'):
    folder=out/label;r=read(folder/'result.json');ss=suites(folder/'reports.zip');raw+=len(ss)
    totals={k:sum(int(s.get(k,'0')) for s in ss) for k in ('tests','failures','errors','skipped')}
    assert totals==r['tests'] and len(ss)==r['reports']
    assert r==summary['attempts'][label]
    hashes=read(folder/'source-hashes.json');compiled=read(folder/'compiled-hashes.json')
    assert len(hashes)==396 and set(hashes)==set(inputs) and len(compiled)==r['compiledFiles']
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
        assert {n for n in initial_inputs if hashes[n]!=initial_inputs[n]}=={production}
        assert not r['passed'] and r['exitCode']==1 and totals==dict(tests=7,failures=7,errors=0,skipped=0)
        assert all(c.find('failure') is not None for s in ss for c in s.findall('testcase'))
        assert {c.get('name') for s in ss for c in s.findall('testcase')}==set(['permissionRevokedDuringSnapshotPreventsCreation', 'serviceReplacementDuringSnapshotPreventsCreation', 'disconnectDuringSnapshotPreventsCreationAndReplies', 'reconnectWithTheSameUuidCannotInheritTheOldProjection', 'permissionRevokedDuringTickSnapshotStopsBeforeUpdating', 'sourceReplacementBetweenTicksStopsEvenIfFrameIdentityMatches', 'taskCancellationFailureDoesNotSkipProjectionCleanup'])
        with zipfile.ZipFile(out/'parent-changed-source.zip') as z:
            name='stargenesis-helstera/src/main/java/dev/stargenesis/helstera/HelsteraProjectionController.java'
            with zipfile.ZipFile(folder/'source.zip') as neg:
                assert (out/'legacy-with-injection.java').read_bytes()==neg.read(name)
                original=z.read(name).replace(b'\r\n',b'\n').decode('utf-8')
                assert original==subprocess.check_output(['git','show',summary['baseCommit']+':'+name],cwd=root).replace(b'\r\n',b'\n').decode('utf-8')
                assert legacy_code(original).encode('utf-8')==neg.read(name).replace(b'\r\n',b'\n')
        continue
    if label=='final-21':
        assert r['passed'] and r['exitCode']==0 and totals==dict(tests=172,failures=0,errors=0,skipped=0) and len(ss)==15
        assert baseline<=seen and sum((seen-baseline).values())==20
        initial_seen=seen
        continue
    if label in ('final-25','final-retry-25'):
        assert hashes==initial_inputs and not r['passed'] and r['exitCode']==1
        assert totals==dict(tests=56,failures=0,errors=0,skipped=0) and len(ss)==10
        assert seen<=baseline
        log=(folder/'maven.log').read_text(encoding='utf-8',errors='replace')
        assert 'Fatal error compiling' in log and '"this.hashes" is null' in log
        if label=='final-retry-25':
            assert 'com.sun.tools.javac.util.UnsharedNameTable.fromValidUtf' in log
            assert 'com.sun.tools.javac.util.AbstractDiagnosticFormatter.format' in log
        continue
    if label=='negative-preread-25':
        assert {n for n in inputs if hashes[n]!=inputs[n]}=={production}
        assert hashes[production]==initial_inputs[production]
        assert not r['passed'] and r['exitCode']==1 and totals==dict(tests=1,failures=1,errors=0,skipped=0) and len(ss)==1
        assert seen==Counter({('dev.stargenesis.helstera.HelsteraProjectionControllerTest','permissionRevokedDuringSourceAdmissionPreventsSnapshotRead'):1})
        assert all(c.find('failure') is not None and 'expected: <0> but was: <1>' in c.find('failure').get('message','') for s in ss for c in s.findall('testcase'))
        with zipfile.ZipFile(folder/'source.zip') as z:
            old=z.read(production).replace(b'\r\n',b'\n').decode('utf-8')
            before='                var session = new Session(player, world, source());\n'
            assert old.replace(before,before+'                requireCurrent(session);\n')==(root/production).read_text(encoding='utf-8')
        continue
    assert hashes==inputs and initial_seen<=seen
    jdk=label[-2:];observed[jdk]=seen
    assert r['passed'] and r['exitCode']==0 and totals==dict(tests=173,failures=0,errors=0,skipped=0) and len(ss)==15
    assert len(compiled)==summary['compiledFilesPerJdk'][jdk]
    assert baseline<=seen and sum((seen-baseline).values())==21
    optional=Counter(c for s in ss if s.get('name').startswith(('dev.stargenesis.helstera.','dev.stargenesis.cookery.','dev.stargenesis.craftengine.')) for c in cases(s).elements())
    assert sum(optional.values())==117
    prior=Counter()
    for name,digest in summary['defaultReportArchives'][jdk].items():
        path=root/name;assert sha(path.read_bytes())==digest
        for s in suites(path):prior.update(cases(s))
    assert sum(prior.values())==1272 and not (prior & optional) and seen-optional<=prior
    combined[jdk]=prior+optional
    assert sum(combined[jdk].values())==1389 and {c[0] for c in combined[jdk]}==set(inventory)
    default=read(root/f'docs/evidence/p11/default-unit-refresh/runtime-{jdk}.json')['sourceInputs']
    assert len(default)==365 and all(inputs[n]==v for n,v in default.items())
assert raw==summary['archivedOriginalReports']==67 and observed['21']==observed['25'] and combined['21']==combined['25']
assert sorted(observed['21']-baseline)==[tuple(c) for c in summary['newTestCases']]
assert summary['combined']['testsPerJdk']==1389 and summary['combined']['suitesPerJdk']==129
assert read(out/'javac-diagnostic-25/result.json')['exitCode']==0
diagnostic=(out/'javac-diagnostic-25/javac.log').read_bytes().decode('gb18030')
assert '[removal]' in diagnostic and 'PlayerQuitEvent' in diagnostic
assert summary['finalLabels']=={'21':'final-source-21','25':'final-source-25'}
print(json.dumps(dict(passed=True,files=len(manifest),testsPerJdk=173,combinedTestsPerJdk=1389,suites=129,sourceInputs=396)))
