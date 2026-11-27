from collections import Counter
from datetime import datetime, timezone
from pathlib import Path
import json
import subprocess
import sys
import xml.etree.ElementTree as ET

root=Path(__file__).resolve().parents[2]
work=Path(__file__).resolve().parent
sys.path.insert(0,str(root/'scripts'))
import build_release_candidate as builder

def read(path):return json.loads(path.read_text(encoding='utf-8-sig'))
def reports(directory):
    result={}
    for path in directory.rglob('TEST-*.xml'):
        suite=ET.parse(path).getroot()
        name=suite.get('name')
        assert name not in result,name
        result[name]=(path,suite)
    return result
def cases(suite):return Counter((case.get('classname'),case.get('name')) for case in suite.findall('testcase'))

reference=read(work/'full-21/result.json')
assert reference['passed']
inputs=read(work/'full-21/source-hashes.json')
assert inputs==builder.build_input_hashes(root)
baseline=reports(work/'full-21/reports')
groups={name:[] for name in ('core','gameplay','communication','operations')}
for name in sorted(baseline):
    if not name.startswith('dev.stargenesis.paper.'):
        group='core'
    elif name.split('.')[3] in ('arena','blueprint','program','lab') or name.endswith('LabPersistenceTest'):
        group='gameplay'
    elif name.split('.')[3] in ('communication','ecology','factory'):
        group='communication'
    else:group='operations'
    groups[group].append(name)

summary=dict(schemaVersion=1,startedAt=datetime.now(timezone.utc).isoformat(),passed=False,
             purpose='Fresh serial Java25 batches after a full-reactor native-memory crash. Exact test-case identity coverage must match the passing Java21 baseline.',
             reference='full-21/result.json',sourceInputs=len(inputs),batches=[])
output=work/'java25-matrix.json'
output.write_text(json.dumps(summary,indent=2)+'\n')
observed={}
for group,names in groups.items():
    label='java25-'+group
    result_path=work/label/'result.json'
    if not result_path.exists():
        command=[sys.executable,str(work/'run_when_available.py'),'--label',label,'--jdk','25',
                 '--minimum-headroom','1000','--test',','.join(names)]
        completed=subprocess.run(command,cwd=root)
        if completed.returncode:raise SystemExit(completed.returncode)
    result=read(result_path)
    assert result['passed'],label
    assert read(work/label/'source-hashes.json')==inputs,label
    actual=reports(work/label/'reports')
    assert set(actual)==set(names),(label,set(actual)^set(names))
    for name,(path,suite) in actual.items():
        assert name not in observed,name
        assert cases(suite)==cases(baseline[name][1]),(label,name)
        observed[name]=(path,suite)
    summary['batches'].append(dict(result=label+'/result.json',reports=result['reports'],tests=result['tests'],
                                   classNames=names,exactTestCasesMatchJava21=True))
    output.write_text(json.dumps(summary,indent=2)+'\n')
    print(json.dumps(dict(batch=label,passed=True,tests=result['tests'],reports=len(actual))),flush=True)
assert set(observed)==set(baseline)
totals={key:sum(int(suite.get(key,'0')) for path,suite in observed.values()) for key in ('tests','failures','errors','skipped')}
assert totals==reference['tests'] and len(observed)==reference['reports']
assert builder.build_input_hashes(root)==inputs
summary.update(passed=True,endedAt=datetime.now(timezone.utc).isoformat(),tests=totals,reports=len(observed),
               exactTestCasesMatchJava21=True,sourceUnchanged=True)
output.write_text(json.dumps(summary,indent=2)+'\n')
print(json.dumps(dict(passed=True,tests=totals,reports=len(observed),batches=len(groups))),flush=True)
