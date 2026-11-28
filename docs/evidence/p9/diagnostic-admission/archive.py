from collections import Counter
from datetime import datetime, timezone
from pathlib import Path
import hashlib
import json
import re
import shutil
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile

root = Path(__file__).resolve().parents[2]
work = Path(__file__).resolve().parent
sys.path.insert(0,str(root/'scripts'))
import build_release_candidate as builder
def read(path): return json.loads(path.read_text(encoding='utf-8-sig'))
def sha(path): return hashlib.sha256(path.read_bytes()).hexdigest()
def cases(suite): return Counter((c.get('classname'),c.get('name')) for c in suite.findall('testcase'))
base = read(work/'base.json')['baseCommit']
inputs = read(work/'focused-21/source-hashes.json')
before = read(work/'before-21/source-hashes.json')
assert inputs == builder.build_input_hashes(root) == read(work/'focused-25/source-hashes.json')
assert len(inputs) == len(before) == 316 and inputs.keys() == before.keys()
runtime = 'stargenesis-paper/src/main/java/dev/stargenesis/paper/settlement/SettlementDiagnosticsRuntime.java'
test = 'stargenesis-paper/src/test/java/dev/stargenesis/paper/settlement/SettlementDiagnosticsRuntimeTest.java'
assert {n for n in inputs if inputs[n] != before[n]} == {runtime,test}
assert subprocess.check_output(['git','show',base+':'+runtime],cwd=root).replace(b'\r\n',b'\n') == (work/'before-21/source'/runtime).read_bytes().replace(b'\r\n',b'\n')
checks = read(work/'checks.json'); assert all(c['exitCode']==0 for c in checks['checks'])
selected = ['dev.stargenesis.paper.settlement.SettlementDiagnosticsRuntimeTest',
            'dev.stargenesis.paper.settlement.SettlementDiagnosticsControllerTest',
            'dev.stargenesis.paper.runtime.PersistentWorkerTest','dev.stargenesis.paper.runtime.DocumentDirectoryLockTest']
previous = root/'docs/evidence/p10/trust-history'
baseline = Counter()
with zipfile.ZipFile(previous/'java21-operations/reports.zip') as archive:
    for name in archive.namelist():
        suite = ET.fromstring(archive.read(name))
        if suite.get('name') in selected: baseline.update(cases(suite))
assert sum(baseline.values()) == 53
current_methods = re.findall(r'@Test\s+void\s+(\w+)\s*\(', (root/test).read_text(encoding='utf-8'))
assert len(current_methods)==len(set(current_methods))==32
out = root/'docs/evidence/p9/diagnostic-admission'; out.mkdir(parents=True,exist_ok=False)
(out/'.gitattributes').write_text('* -text -whitespace\n',encoding='utf-8',newline='\n')
all_cases = {}
report_count=0
for label in ('before-21','focused-21','focused-25'):
    src=work/label; result=read(src/'result.json')
    expected=before if label=='before-21' else inputs
    assert read(src/'source-hashes.json')==expected
    builder.verify_build_inputs(src/'source',(),expected)
    reports=sorted((src/'reports').rglob('TEST-*.xml'))
    totals={k:0 for k in ('tests','failures','errors','skipped')}; seen=Counter(); suites=set()
    for path in reports:
        suite=ET.parse(path).getroot(); assert suite.get('name') not in suites
        suites.add(suite.get('name')); seen.update(cases(suite))
        for key in totals: totals[key]+=int(suite.get(key,'0'))
    assert result['tests']==totals and result['sourceUnchanged'] and result['reports']==len(reports)
    if label=='before-21':
        assert totals==dict(tests=3,failures=3,errors=0,skipped=0) and result['exitCode']==1 and not result['passed']
    else:
        assert totals==dict(tests=64,failures=0,errors=0,skipped=0) and result['exitCode']==0 and result['passed']
        assert suites==set(selected) and baseline<=seen and sum((seen-baseline).values())==11
        assert {method for cls,method in seen if cls==selected[0]}==set(current_methods)
    all_cases[label]=seen; report_count+=len(reports)
    target=out/label;target.mkdir()
    for name in ('result.json','source-hashes.json','maven.log'):shutil.copy2(src/name,target/name)
    with zipfile.ZipFile(target/'reports.zip','x',zipfile.ZIP_DEFLATED) as archive:
        for path in reports:archive.write(path,path.relative_to(src/'reports').as_posix())
assert all_cases['focused-21']==all_cases['focused-25'] and all_cases['before-21']<=all_cases['focused-21']
assert report_count==9
for label,name,hashes in (('before-21','before-source.zip',before),('focused-21','source.zip',inputs)):
    with zipfile.ZipFile(out/name,'x',zipfile.ZIP_DEFLATED) as archive:
        for n,digest in hashes.items():
            file=work/label/'source'/n;assert sha(file)==digest;archive.write(file,n)
for name in ('base.json','checks.json','check-0.log','admission.jsonl','validate.py','run_when_available.py','archive.py','verify.py'):
    shutil.copy2(work/name,out/name)
summary=dict(recordedAt=datetime.now(timezone.utc).isoformat(),baseCommit=base,newTests=11,selectedSuites=selected,
             testsPerJdk=64,reportsPerJdk=4,archivedReports=9,sourceInputs=316,
             sourceSha256={name:inputs[name] for name in (runtime,test)},exactTestCasesMatchAcrossJdks=True,
             oldImplementation=dict(tests=3,failures=3,errors=0,skipped=0,exitCode=1,
                 scope='Original runtime plus10 new test methods in the isolated test source; only three selected regressions executed. The final source adds one more global-bound test. Baseline runtime is verified against the parent commit.'),
             change='Diagnostics retain cancelled/expired queued or executing reads until the worker exits, prevent expired query duplicates, and enforce eight slots per player UUID, local console or all polling senders within the32 global slots. Completed responses release on delivery/collection/expiry; rejection and repeated callbacks release only their job.',
             limits=['Four relevant suites only; both JDK21 and25 compile all five base module main/test sources in isolated copies then execute64 selected tests. No full default suite or optional profiles rerun; earlier917-case results belong to the parent source.',
                     'A selected test class now has32 cases, including11 additions. Existing53 selected cases are preserved exactly. Future default count928 and optional all-profile972 are inventory expectations, not fresh full-run evidence.',
                     'Temporary files and Bukkit scheduler/sender proxies; no server, actual RCON, provider, candidate or phase acceptance. Settlement execution and review service registration remain unchanged.',
                     'Per-caller limits do not guarantee strict fairness or interrupt a blocked read. All non-scheduled senders share the polling bucket. Reconnect retains UUID quota; callbacks remain tied to original Player identity.',
                     'Shutdown closes admission permanently, invalidates outputs and may clear indices; a running read still retains the worker directory lease until executor termination.',
                     'Serial Maven192MiB heaps,128MiB metaspace and1000MiB physical/commit admission;256MiB disk and no other Java at admission. Failed admission checks were not test executions.',
                     'Module boundary check passed. Python/Node production code unchanged; their suites not rerun.'])
(out/'summary.json').write_text(json.dumps(summary,indent=2,ensure_ascii=False)+'\n',encoding='utf-8')
manifest={p.relative_to(out).as_posix():dict(sha256=sha(p),bytes=p.stat().st_size) for p in sorted(out.rglob('*')) if p.is_file()}
(out/'manifest.json').write_text(json.dumps(manifest,indent=2)+'\n')
print(json.dumps(dict(files=len(manifest),reports=report_count,testsPerJdk=64,newTests=11,sourceInputs=316)))
