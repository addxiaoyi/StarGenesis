from pathlib import Path
import hashlib,json,shutil,subprocess,tarfile

ROOT=Path(__file__).resolve().parents[2]
WORK=Path(__file__).resolve().parent
DEST=ROOT/'docs/evidence/p4/protocol-identifiers-20261129'
DEST.mkdir()

def copy(source,relative=None):
    target=DEST/(relative if relative is not None else source.relative_to(WORK))
    target.parent.mkdir(parents=True,exist_ok=True);shutil.copy2(source,target)

for path in WORK.iterdir():
    if path.is_file() and path.name!='archive-result.json' and path.suffix in ['.py','.java','.json','.jsonl','.log','.gz']:copy(path)
for label in ['baseline','java21','java25']:
    for path in (WORK/label).rglob('*'):
        if path.is_file() and path.suffix!='.jar' and 'compatibility' not in path.relative_to(WORK/label).parts:copy(path)
    with tarfile.open(DEST/label/'compatibility.tar.gz','w:gz') as archive:
        for path in sorted((WORK/label/'compatibility').rglob('*')):
            if path.is_file():archive.add(path,arcname=str(path.relative_to(WORK/label/'compatibility')))
for label in ['runtime-scripts','initial-fixture','premature-validation','probe-classes']:
    for path in (WORK/label).rglob('*'):
        if path.is_file() and '__pycache__' not in path.parts:copy(path)
for label in ['paper-protocol','folia-protocol']:
    result=json.loads((WORK/(label+'-runtime.json')).read_text())
    assert result['passed'] and all(result['checks'].values())
    directory=WORK/(label+'-runtime')
    for server in result['servers'].values():copy(directory/server['log_file'])
    for path in directory.rglob('*.state'):copy(path)
    # Some snapshots use other extensions; include precisely the captured evidence referenced by the report.
    def snapshots(value):
        if isinstance(value,dict):
            if 'file' in value and 'sha256' in value:
                source=directory/value['file']
                assert hashlib.sha256(source.read_bytes()).hexdigest()==value['sha256'];copy(source)
            for sub in value.values():snapshots(sub)
        elif isinstance(value,list):
            for sub in value:snapshots(sub)
    snapshots(result)
diff=subprocess.check_output(['git','diff','--','stargenesis-api','stargenesis-design','stargenesis-sim','stargenesis-paper','docs/PROTOCOL_ENGINE.md','docs/PRODUCT_CONTRACT.md'],cwd=ROOT)
(DEST/'tracked-changes.diff').write_bytes(diff)
files={str(path.relative_to(DEST)):hashlib.sha256(path.read_bytes()).hexdigest() for path in sorted(DEST.rglob('*')) if path.is_file()}
(DEST/'manifest.json').write_text(json.dumps(files,indent=2)+'\n')
print(json.dumps({'files':len(files),'bytes':sum(p.stat().st_size for p in DEST.rglob('*') if p.is_file()),'destination':str(DEST)},indent=2))
