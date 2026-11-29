from pathlib import Path
from collections import Counter
import hashlib,json,re,subprocess,sys,xml.etree.ElementTree as ET,zipfile

root=next(p for p in Path(__file__).resolve().parents if (p/'scripts/build_release_candidate.py').is_file())
out=root/'docs/evidence/p10/command-text'
read=lambda p:json.loads(p.read_text(encoding='utf-8-sig'))
sha=lambda b:hashlib.sha256(b).hexdigest()
manifest=read(out/'manifest.json');summary=read(out/'summary.json');base=summary['baseCommit']
assert {p.relative_to(out).as_posix() for p in out.rglob('*') if p.is_file()}==set(manifest)|{'manifest.json'}
for name,entry in manifest.items():
    data=(out/name).read_bytes();assert len(data)==entry['bytes'] and sha(data)==entry['sha256']
    if '--staged' in sys.argv:assert subprocess.check_output(['git','show',':'+(out/name).relative_to(root).as_posix()],cwd=root)==data
if '--staged' in sys.argv:assert subprocess.check_output(['git','show',':'+(out/'manifest.json').relative_to(root).as_posix()],cwd=root)==(out/'manifest.json').read_bytes()
inputs=read(out/'final-21/source-hashes.json');assert inputs==read(out/'final-25/source-hashes.json') and len(inputs)==399
assert all(inputs[n]==h for n,h in summary['sourceSha256'].items()) and len(summary['sourceSha256'])==7
for name,digest in inputs.items():
    data=(root/name).read_bytes();assert sha(data)==digest
    if '--staged' in sys.argv:assert subprocess.check_output(['git','show',':'+name],cwd=root).replace(b'\r\n',b'\n')==data.replace(b'\r\n',b'\n')
with zipfile.ZipFile(out/'parent-changed-source.zip') as z:
    for name in z.namelist():assert z.read(name)==subprocess.check_output(['git','show',base+':'+name],cwd=root)
def suites(path):
    with zipfile.ZipFile(path) as z:
        assert len(z.namelist())==len(set(z.namelist()))
        return [ET.fromstring(z.read(n)) for n in z.namelist()]
def cases(ss):return Counter((c.get('classname'),c.get('name')) for s in ss for c in s.findall('testcase'))
def totals(ss):return {k:sum(int(s.get(k,'0')) for s in ss) for k in ('tests','failures','errors','skipped')}
selected=set(read(out/'selection.json')['classes']);assert len(selected)==19
baseline=read(out/'baseline.json');previous=Counter(tuple(c) for c in baseline['cases']);assert sum(previous.values())==324
reconstructed=Counter()
for name,digest in baseline['archives'].items():
    path=root/name;assert sha(path.read_bytes())==digest
    reconstructed.update(cases([s for s in suites(path) if s.get('name') in selected]))
assert reconstructed==previous
all_cases={};reports=0
for label in ('negative-21','final-21','final-25'):
    folder=out/label;r=read(folder/'result.json');ss=suites(folder/'reports.zip');reports+=len(ss)
    assert r['sourceUnchanged'] and r['dependenciesUnchanged'] and r['noJvmDiagnostics'] and not r['resourceGuard']['aborted']
    assert r['admission']['otherJavaProcesses']==0 and min(r['admission']['physicalMiB'],r['admission']['commitMiB'])>=1000
    assert r['admission']['diskMiB']>=1024 and r['resourceGuard']['minimumAvailableMiB']==384
    assert min(r['resourceGuard']['minimumPhysicalMiB'],r['resourceGuard']['minimumCommitMiB'])>=384
    assert r['resourceGuard']['minimumFreeDiskMiB']>=128
    assert totals(ss)==r['tests'] and len(ss)==r['reports']
    for archive,record in (('source.zip','source-hashes.json'),('compiled.zip','compiled-hashes.json')):
        expected=read(folder/record)
        with zipfile.ZipFile(folder/archive) as z:
            assert len(z.namelist())==len(expected) and {n:sha(z.read(n)) for n in z.namelist()}==expected
    for name,digest in read(folder/'test-dependencies.json').items():assert sha(Path(name).read_bytes())==digest
    provider=read(folder/'provider-dependencies.json')
    for name,digest in provider['artifacts'].items():assert sha(Path(name).read_bytes())==digest
    for category in ('locks','historicalPreparationEvidence'):
        for name,digest in provider[category].items():assert sha((root/name).read_bytes())==digest
    if label=='negative-21':
        assert not r['passed'] and r['exitCode']==1 and r['tests']==dict(tests=10,failures=9,errors=0,skipped=0)
        with zipfile.ZipFile(folder/'source.zip') as z:
            for name in z.namelist():
                if '/src/main/' in name or name.endswith('pom.xml'):
                    assert z.read(name).replace(b'\r\n',b'\n')==subprocess.check_output(['git','show',base+':'+name],cwd=root).replace(b'\r\n',b'\n')
    else:
        assert r['passed'] and r['exitCode']==0 and r['tests']==dict(tests=334,failures=0,errors=0,skipped=0)
        assert read(folder/'source-hashes.json')==inputs and {s.get('name') for s in ss}==selected
        expected_jdk=label.rsplit('-',1)[1]
        for suite in ss:
            properties={p.get('name'):p.get('value') for p in suite.find('properties')}
            assert properties['java.specification.version']==expected_jdk
        compiled=read(folder/'compiled-hashes.json')
        assert len(compiled)==summary['compiledFilesPerJdk'][expected_jdk]
        with zipfile.ZipFile(folder/'compiled.zip') as z:
            modules=set()
            for name in z.namelist():
                if '/target/classes/' in name and name.endswith('.class'):
                    modules.add(name.split('/')[0]);data=z.read(name)
                    assert data[:4]==bytes.fromhex('cafebabe') and int.from_bytes(data[6:8],'big')==65
            assert modules=={'stargenesis-'+m for m in ('api','design','sim','integrations','paper','helstera','craftengine','cookery')}
        current=cases(ss);assert previous<=current and sum((current-previous).values())==10
        assert all(n==1 for n in current.values())
        all_cases[label]=current
        assert sum(int(s.get('tests')) for s in ss if s.get('name').startswith(('dev.stargenesis.cookery.','dev.stargenesis.craftengine.','dev.stargenesis.helstera.')))==117
assert all_cases['final-21']==all_cases['final-25'] and reports==summary['originalReports']==41
assert summary['newTests']==10 and summary['relatedTestsPerJdk']==334
print(json.dumps(dict(passed=True,files=len(manifest),sourceInputs=399,relatedTestsPerJdk=334,classes=19,newTests=10,originalReports=41)))
