from pathlib import Path
from collections import Counter
import hashlib
import json
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile

root=Path(__file__).resolve().parents[2]
folder=root/'docs/evidence/p9/diagnostic-worker'
def read(path):return json.loads(path.read_text(encoding='utf-8-sig'))
def sha(data):return hashlib.sha256(data).hexdigest()
manifest=read(folder/'manifest.json')['files']
assert {p.relative_to(folder).as_posix() for p in folder.rglob('*') if p.is_file()}==set(manifest)|{'manifest.json'}
for name,row in manifest.items():
    data=(folder/name).read_bytes()
    assert len(data)==row['bytes'] and sha(data)==row['sha256'],name
summary=read(folder/'summary.json')
assert summary['unitChecksPassed'] and not summary['phaseGatesPassed'] and summary['newTests']==23
for row in summary['java'].values():
    result=read(folder/row['result'])
    assert result['passed'] and row['tests']==result['tests'] and row['reports']==result['reports']
assert summary['focused']['tests']==read(folder/summary['focused']['result'])['tests']['tests']
matrix=read(folder/'java25-matrix.json')
assert matrix['passed'] and matrix['exactTestCasesMatchJava21'] and matrix['sourceUnchanged']
labels=['before-21','focused-21a','focused-21','full-21','full-25']+[Path(batch['result']).parts[0] for batch in matrix['batches']]
reports=0
identities={}
for label in labels:
    result=read(folder/label/'result.json')
    with zipfile.ZipFile(folder/label/'reports.zip') as archive:
        names=archive.namelist()
        assert len(names)==result['reports'] and len(names)==len(set(names))
        assert {key:sum(int(ET.fromstring(archive.read(name)).get(key,'0')) for name in names)
                for key in ('tests','failures','errors','skipped')}==result['tests']
        if label in ('focused-21','full-21','full-25','java25-operations'):
            new=[name for name in names if name.endswith('SettlementDiagnosticsRuntimeTest.xml')]
            assert len(new)==1 and int(ET.fromstring(archive.read(new[0])).get('tests'))==21
            controller=[name for name in names if name.endswith('SettlementDiagnosticsControllerTest.xml')]
            assert len(controller)==1 and int(ET.fromstring(archive.read(controller[0])).get('tests'))==14
        identities[label]=Counter((case.get('classname'),case.get('name')) for name in names
                                  for case in ET.fromstring(archive.read(name)).findall('testcase'))
        reports+=len(names)
    inputs=read(folder/label/'source-hashes.json')
    with zipfile.ZipFile(folder/label/'sources.zip') as archive:
        assert len(archive.namelist())==len(inputs) and set(archive.namelist())==set(inputs)
        for name,expected in inputs.items():
            assert sha(archive.read(name))==expected,(label,name)
            if label in ('focused-21','full-21','full-25') or label.startswith('java25-'):assert sha((root/name).read_bytes())==expected,name
observed=Counter()
count=0
for batch in matrix['batches']:
    label=Path(batch['result']).parts[0]
    result=read(folder/batch['result'])
    assert result['passed'] and result['exitCode']==0 and batch['tests']==result['tests'] and batch['reports']==result['reports']
    assert not (set(observed)&set(identities[label])),label
    observed.update(identities[label]); count+=result['reports']
assert observed==identities['full-21'] and count==matrix['reports']
assert len(observed)==matrix['tests']['tests']
failed=read(folder/'full-25/result.json')
assert not failed['passed'] and failed['exitCode']!=0
assert 'Failed to commit metaspace' in (folder/'full-25/hs_err_pid25192.log').read_text(errors='replace')
if '--staged' in sys.argv:
    for name in [*manifest,'manifest.json']:
        assert subprocess.check_output(['git','show',':docs/evidence/p9/diagnostic-worker/'+name],cwd=root)==(folder/name).read_bytes(),name
    for name in ('stargenesis-paper/src/main/java/dev/stargenesis/paper/StarGenesisPlugin.java',
                 'stargenesis-paper/src/main/java/dev/stargenesis/paper/settlement/SettlementDiagnosticsController.java',
                 'stargenesis-paper/src/main/java/dev/stargenesis/paper/settlement/SettlementDiagnosticsRuntime.java',
                 'stargenesis-paper/src/test/java/dev/stargenesis/paper/settlement/SettlementDiagnosticsControllerTest.java',
                 'stargenesis-paper/src/test/java/dev/stargenesis/paper/settlement/SettlementDiagnosticsRuntimeTest.java'):
        assert subprocess.check_output(['git','show',':'+name],cwd=root)==(root/name).read_bytes(),name
print(json.dumps({'passed':True,'files':len(manifest),'reports':reports,'staged':'--staged' in sys.argv}))
