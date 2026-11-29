from pathlib import Path
from collections import Counter
import hashlib, json, subprocess, sys, zipfile
import xml.etree.ElementTree as ET

root = next(p for p in Path(__file__).resolve().parents if (p/'scripts/build_release_candidate.py').is_file())
out = root/'docs/evidence/p11/editor-command-flows'
read = lambda p: json.loads(p.read_text(encoding='utf-8-sig'))
sha = lambda data: hashlib.sha256(data).hexdigest()
normalize = lambda data: data.replace(b'\r\n',b'\n')
staged = '--staged' in sys.argv
manifest = read(out/'manifest.json')
assert {p.relative_to(out).as_posix() for p in out.rglob('*') if p.is_file()} == set(manifest)|{'manifest.json'}
for name, record in manifest.items():
    data = (out/name).read_bytes()
    assert dict(bytes=len(data),sha256=sha(data)) == record, name
    if staged: assert subprocess.check_output(['git','show',':'+(out/name).relative_to(root).as_posix()],cwd=root) == data, name
if staged: assert subprocess.check_output(['git','show',':'+(out/'manifest.json').relative_to(root).as_posix()],cwd=root) == (out/'manifest.json').read_bytes()
summary = read(out/'summary.json'); base = read(out/'base.json'); inputs = read(out/'source-hashes.json')
assert len(inputs) == summary['sourceInputs'] == 408
for name, digest in inputs.items():
    data = (root/name).read_bytes(); assert sha(data) == digest, name
    if staged: assert normalize(subprocess.check_output(['git','show',':'+name],cwd=root)) == normalize(data), name
with zipfile.ZipFile(out/'before-source.zip') as z:
    assert {n:sha(z.read(n)) for n in z.namelist()} == base['sourceHashes']
    for name in z.namelist():
        assert normalize(subprocess.check_output(['git','show',base['commit']+':'+name],cwd=root)) == normalize(z.read(name))
baseline = read(out/'baseline.json'); previous = Counter(tuple(c) for c in baseline['cases'])
assert len(previous) == sum(previous.values()) == 186
for name, digest in baseline['priorReportArchives'].items(): assert sha((root/name).read_bytes()) == digest
observed_previous = Counter()
for name in baseline['priorReportArchives']:
    with zipfile.ZipFile(root/name) as z:
        for entry in z.namelist():
            if not entry.endswith('.xml'): continue
            suite = ET.fromstring(z.read(entry))
            if suite.get('name') not in {c[0] for c in previous}: continue
            assert not any(int(suite.get(k,'0')) for k in ('failures','errors','skipped'))
            for c in suite.findall('testcase'):
                method = c.get('name'); method = method[:-2] if method.endswith('()') else method
                observed_previous[(c.get('classname'),method)] += 1
assert observed_previous == previous
dependency_baseline = read(out/'dependency-baseline.json')
assert sha((root/dependency_baseline['evidence']).read_bytes()) == dependency_baseline['sha256']
known = read(root/dependency_baseline['evidence'])['dependencySha256']
cases = {}; report_count = 0
for label in ('java21-initial','java21-final','java25-final','java25-fresh-compiler','java25-current','java21-current'):
    folder = out/label; result = read(folder/'result.json'); selection = read(folder/'selection.json')
    incomplete = label in ('java25-final','java25-fresh-compiler')
    assert result['passed'] == (not incomplete) and result['exitCode'] == (1 if incomplete else 0)
    assert all(result[k] for k in ('sourceUnchanged','dependenciesUnchanged','consistentReports','noJvmDiagnostics'))
    assert result['exactCaseInventory'] == result['exactClassInventory'] == (not incomplete)
    hashes = read(folder/'source-hashes.json')
    with zipfile.ZipFile(folder/'source.zip') as z:
        assert len(z.namelist()) == len(set(z.namelist())) == len(hashes)
        assert {n:sha(z.read(n)) for n in z.namelist()} == hashes == selection['sourceHashes']
    with zipfile.ZipFile(folder/'compiled.zip') as z:
        compiled = read(folder/'compiled-hashes.json')
        assert len(z.namelist()) == len(set(z.namelist())) == len(compiled) == result['compiledFiles']
        assert {n:sha(z.read(n)) for n in z.namelist()} == compiled
    if label in summary['finalLabels'].values(): assert hashes == inputs
    for name in base['sourceHashes']: assert hashes[name] == inputs[name]
    dependencies = read(folder/'test-dependencies.json')
    assert dependencies and all(known.get(p) == h for p,h in dependencies.items())
    totals = dict(tests=0,failures=0,errors=0,skipped=0); actual = Counter(); suites = set()
    with zipfile.ZipFile(folder/'reports.zip') as z:
        assert len(z.namelist()) == len(set(z.namelist())) == result['reports']
        report_count += len(z.namelist())
        for name in z.namelist():
            suite = ET.fromstring(z.read(name)); entries = suite.findall('testcase')
            assert suite.get('name') not in suites; suites.add(suite.get('name'))
            assert len(entries) == int(suite.get('tests'))
            for key in totals: totals[key] += int(suite.get(key,'0'))
            for c in entries:
                assert c.get('classname') == suite.get('name') and c.get('name')
                assert not any(c.find(tag) is not None for tag in ('failure','error','skipped','flakyFailure','flakyError','rerunFailure','rerunError'))
                method = c.get('name'); method = method[:-2] if method.endswith('()') else method
                actual[(c.get('classname'),method)] += 1
    expected_count = 75 if incomplete else (30 if label.endswith('initial') else 216)
    assert totals == result['tests'] == dict(tests=expected_count,failures=0,errors=0,skipped=0)
    assert len(actual) == sum(actual.values()) == expected_count
    assert actual == Counter(tuple(c) for c in result['cases'])
    if incomplete:
        assert actual < Counter(tuple(c) for c in selection['cases']) and len(suites) == 5
        assert b'com.sun.tools.javac.util.UnsharedNameTable' in (folder/'maven.log').read_bytes()
    else:
        assert actual == Counter(tuple(c) for c in selection['cases']) and suites == set(selection['classes'])
    cases[label] = actual
    admission = result['admission']; guard = result['resourceGuard']
    assert admission['ready'] and admission['stableSamples'] >= 3 and not admission['otherJavaProcesses']
    assert min(admission['physicalMiB'],admission['commitMiB']) >= 1000 and admission['diskMiB'] >= 1024
    assert not guard['aborted'] and min(guard['minimumPhysicalMiB'],guard['minimumCommitMiB']) >= 384 and guard['minimumFreeDiskMiB'] >= 256
assert cases['java21-final'] == cases['java21-current'] == cases['java25-current'] and previous <= cases['java21-current']
added = cases['java21-current']-previous
assert len(added) == summary['newTests'] == 30 and report_count == summary['originalReports'] == 75
initial = cases['java21-initial'].copy()
old = ('dev.stargenesis.paper.program.ProgramControllerTest','failedSavePreservesDraftDebuggerAndStoredBytesUntilRetry')
new = (old[0],'failedSavePreservesDraftDebuggerAndStoredProgramUntilRetry')
assert initial.pop(old) == 1; initial[new] += 1
assert initial == added
assert summary['changedSources'] == {name:inputs[name] for name in summary['changedSources']}
assert all(check['exitCode'] == 0 for check in read(out/'checks.json'))
retry = read(out/'compiler-retry.json')
assert retry['option'] in read(out/'java25-fresh-compiler/result.json')['command']
assert retry['option'] not in read(out/retry['retry']/'result.json')['command']
assert b'${maven.compiler.compilerReuseStrategy}' in (out/'compiler-plugin.xml').read_bytes()
print(json.dumps(dict(passed=True,newTests=30,relatedTestsPerJdk=216,relatedClasses=21,originalReports=75,sourceInputs=408,staged=staged)))
