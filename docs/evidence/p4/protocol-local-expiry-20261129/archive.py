import gzip,hashlib,json,shutil,tarfile,zipfile
from pathlib import Path
from run import ROOT,WORK

sha=lambda p:hashlib.sha256(p.read_bytes()).hexdigest()
for file,digest in json.loads((WORK/'source-hashes.json').read_text()).items():assert sha(ROOT/file)==digest
for file,digest in json.loads((WORK/'script-hashes.json').read_text()).items():assert sha(ROOT/file)==digest
DEST=ROOT/'docs/evidence/p4/protocol-local-expiry-20261129';DEST.mkdir()
def copy(source,target):
    target.parent.mkdir(parents=True,exist_ok=True)
    if source.suffix=='.txt':target.with_suffix('.txt.gz').write_bytes(gzip.compress(source.read_bytes(),mtime=0))
    else:shutil.copyfile(source,target)
for p in WORK.iterdir():
    if p.is_file() and p.suffix in ['.json','.log','.py','.java'] and not (p.name.startswith('archive') and p.suffix in ['.json','.log']):copy(p,DEST/p.name)
for label in ['baseline','focused','runtime-scripts']:
    for p in (WORK/label).rglob('*'):
        if p.is_file() and p.name!='plugin.jar':copy(p,DEST/label/p.relative_to(WORK/label))
for label in ['java21','java25']:
    for name in ['build.json','reports.tar.gz']:copy(WORK/label/name,DEST/(label+'-'+name))
with tarfile.open(DEST/'candidate-source.tar.gz','w:gz') as archive:
    for p in sorted((WORK/'source').rglob('*')):
        if p.is_file():archive.add(p,arcname=str(p.relative_to(WORK/'source')))
shutil.copyfile(ROOT/'docs/evidence/p4/protocol-receipt-precedence-20261129/protocol_review.py',DEST/'protocol_review.py')
comparison={};artifacts={}
for label in ['baseline','java21','java25']:
    jar=WORK/label/'plugin.jar'
    with zipfile.ZipFile(jar) as archive:entries={n:hashlib.sha256(archive.read(n)).hexdigest() for n in archive.namelist() if not n.endswith('/')}
    artifacts[label]=dict(sha256=sha(jar),entries=entries)
    if label!='baseline':
        previous=artifacts['baseline']['entries']
        comparison[label]=dict(changed=sorted(n for n in entries.keys()&previous.keys() if entries[n]!=previous[n]),added=sorted(entries.keys()-previous.keys()),removed=sorted(previous.keys()-entries.keys()))
(DEST/'artifacts.json').write_text(json.dumps(artifacts,indent=2)+'\n')
(DEST/'artifact-comparison.json').write_text(json.dumps(comparison,indent=2)+'\n')
for label in ['baseline','java21','java25']:
    with zipfile.ZipFile(WORK/label/'plugin.jar') as archive:
        for name in comparison['java21']['changed']+comparison['java21']['added']:
            if name not in archive.namelist():continue
            path=DEST/'changed-classes'/label/name;path.parent.mkdir(parents=True,exist_ok=True);path.write_bytes(archive.read(name))
def runtime(source,target):
    for name in ['server.log','commands.log','server.properties','eula.txt','ops.json','plugins/StarGenesis/config.yml']:
        copy(source/name,target/name)
    for p in source.rglob('*.state'):copy(p,target/p.relative_to(source))
for label in ['baseline','paper','folia','paper-completion','folia-completion']:runtime(WORK/(label+'-runtime'),DEST/(label+'-runtime'))
first=WORK/'first-runtime-fixture'
for p in first.iterdir():
    if p.is_file():copy(p,DEST/'first-runtime-fixture'/p.name)
runtime(first/'baseline-runtime',DEST/'first-runtime-fixture/baseline-runtime')
processes=[]
for p in sorted(DEST.rglob('*-command.json')):
    record=json.loads(p.read_text());assert record['exit_code'] in [0,1] and not Path('/proc',str(record['pid'])).exists()
    processes.append(dict(record=str(p.relative_to(DEST)),pid=record['pid'],exit_code=record['exit_code'],exited=True))
for p in sorted(DEST.rglob('*-runtime.json')):
    record=json.loads(p.read_text());fixture=record['fixture']
    for stage in ['compile','archive']:
        pid=fixture[stage+'_pid'];assert fixture[stage+'_exit']==0 and not Path('/proc',str(pid)).exists()
        processes.append(dict(record=str(p.relative_to(DEST))+':'+stage,pid=pid,exit_code=0,exited=True))
    for row in record['lifecycles']:
        assert row['exit_code']==0 and not Path('/proc',str(row['pid'])).exists()
        processes.append(dict(record=str(p.relative_to(DEST))+':server',pid=row['pid'],exit_code=0,exited=True))
(DEST/'processes.json').write_text(json.dumps(processes,indent=2)+'\n')
(DEST/'manifest.json').write_text(json.dumps({str(p.relative_to(DEST)):sha(p) for p in sorted(DEST.rglob('*')) if p.is_file()},indent=2)+'\n')
print('archived',len(json.loads((DEST/'manifest.json').read_text())),'payloads;',len(processes),'recorded processes exited')
