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
sys.path.insert(0, str(root / 'scripts'))
import build_release_candidate as builder
read = lambda path: json.loads(path.read_text(encoding='utf-8'))
sha = lambda path: hashlib.sha256(path.read_bytes()).hexdigest()
matrix = read(work / 'matrix.json')
assert matrix['passed']
inputs = read(work / 'focused-21a/source-hashes.json')
assert inputs == builder.build_input_hashes(root)
tracked = set(subprocess.check_output(['git', 'ls-files'], cwd=root, text=True).splitlines())
new_sources = {'stargenesis-paper/src/main/java/dev/stargenesis/paper/design/DesignCommandRuntime.java',
               'stargenesis-paper/src/test/java/dev/stargenesis/paper/design/DesignCommandRuntimeTest.java'}
assert set(inputs) - tracked == new_sources
assert len(inputs) == 315
implementation = read(work / 'implementation.json')
for name, expected in implementation['files'].items(): assert sha(root / name) == expected, name
checks = read(work / 'checks.json')
assert all(item['exitCode'] == 0 for item in checks['checks'])
assert checks['workflowSha256'] == sha(root / 'scripts/offline_client_workflow_smoke.cjs')
out = root / 'docs/evidence/p10/command-worker'
out.mkdir(parents=True, exist_ok=False)
(out / '.gitattributes').write_text('* -text -whitespace\n', encoding='utf-8', newline='\n')
labels = ['focused-21a'] + [Path(row['result']).parent.as_posix() for row in matrix['batches']]
report_count = 0
result_rows = {}
for label in labels:
    folder, target = work / label, out / label
    result = read(folder / 'result.json')
    assert result['passed'] and result['exitCode'] == 0
    assert read(folder / 'source-hashes.json') == inputs
    builder.verify_build_inputs(folder / 'source', (), inputs)
    reports = sorted((folder / 'reports').rglob('TEST-*.xml'))
    assert len(reports) == result['reports']
    totals = {key: sum(int(ET.parse(path).getroot().get(key, '0')) for path in reports)
              for key in ('tests','failures','errors','skipped')}
    assert totals == result['tests']
    assert not any(totals[key] for key in ('failures','errors','skipped'))
    target.mkdir()
    for name in ('result.json','source-hashes.json','maven.log'): shutil.copy2(folder/name,target/name)
    with zipfile.ZipFile(target/'reports.zip','x',zipfile.ZIP_DEFLATED) as archive:
        for path in reports: archive.write(path,path.relative_to(folder/'reports').as_posix())
    report_count += len(reports)
    result_rows[label] = result
for jdk in ('21','25'):
    rows = [row for row in matrix['batches'] if row['jdk'] == jdk]
    assert len(rows) == 4
    assert sum(row['tests']['tests'] for row in rows) == 896
    assert sum(row['reports'] for row in rows) == 104
assert report_count == 213
with zipfile.ZipFile(out/'source.zip','x',zipfile.ZIP_DEFLATED) as archive:
    for name, expected in inputs.items():
        path = work/'focused-21a/source'/name
        assert sha(path) == expected
        archive.write(path,name)
for name in ('matrix.py','matrix.json','validate.py','run_when_available.py','archive.py','verify.py','admission.jsonl',
             'checks.json','check-0.log','check-1.log','implementation.json'):
    shutil.copy2(work/name,out/name)
shutil.copy2(root/'scripts/offline_client_workflow_smoke.cjs',out/'offline_client_workflow_smoke.cjs.txt')
summary = {
    'recordedAt': datetime.now(timezone.utc).isoformat(), 'baseCommit': implementation['baseCommit'],
    'change': 'Registered publisher/import commands use leased serial workers, current scheduled authorization, bounded responses and explicit non-reexecuting receipt lookup. RCON confirms from fresh permitted polling invocations and never retains its sender buffer.',
    'newTests': 25, 'focused': {'tests':70,'reports':5}, 'java': matrix['java'], 'archivedReports':report_count,
    'sourceInputs': len(inputs), 'exactTestCasesMatchAcrossJdks':True,'completeDefaultSuiteSourceInventory':True,
    'sourceSha256':implementation['files'],
    'limits':[
        'Five base modules only; real temporary storage and ephemeral Ed25519 keys, actual PersistentWorker, strict Bukkit sender/scheduler proxies.',
        'No Paper/Folia/RCON server, optional bridge, new candidate, production key or acceptance run. Node syntax and module boundary checks passed; updated workflow has not been run on a server.',
        'Permission is rechecked immediately before entering storage, not held atomically through lock acquisition or commit; an entered write may complete after revocation/shutdown.',
        'Results are bounded in-memory snapshots for60s; re-polling does not revalidate historical trust or execute again. Restart/expiration loses receipts, not committed files.',
        'RCON has no stable cross-invocation principal. Unpredictable receipt possession plus current publisher permission authorizes confirmation/result retrieval; do not disclose tokens.',
        'One service holds32 queued/running/completed receipt slots. Queue deadline30s, permission wait5s, output10 lines of512 codepoints. Capacity includes completed receipts until expiration.',
        'Initial memory admission denials were not test runs. All final batches passed fresh admission and exited0; shared host memory/disk load varied.',
        'No old-implementation failure run claimed: these tests exercise the newly introduced runtime API; pre-existing33 controller regressions also passed.',
    ],
}
(out/'summary.json').write_text(json.dumps(summary,indent=2,ensure_ascii=False)+'\n',encoding='utf-8')
manifest = {p.relative_to(out).as_posix():{'sha256':sha(p),'bytes':p.stat().st_size}
            for p in sorted(out.rglob('*')) if p.is_file()}
(out/'manifest.json').write_text(json.dumps(manifest,indent=2)+'\n',encoding='utf-8')
print(json.dumps({'files':len(manifest),'reports':report_count,'sourceInputs':len(inputs),'java':matrix['java']},indent=2))
