import hashlib,json,re,shutil,zipfile
from pathlib import Path
from run import ROOT,WORK

sha=lambda p:hashlib.sha256(p.read_bytes()).hexdigest()
for name,digest in json.loads((WORK/'source-hashes.json').read_text()).items():assert sha(ROOT/name)==digest
DEST=ROOT/'docs/evidence/p4/protocol-clock-skew-20261129';DEST.mkdir()
for p in WORK.iterdir():
    if p.is_file() and p.suffix in ['.json','.jsonl','.log','.java','.py','.patch','.gz']:
        if p.name.startswith('archive') and p.suffix in ['.json','.log']:continue
        shutil.copyfile(p,DEST/p.name)
failure=DEST/'first-archive';failure.mkdir()
for p in (WORK/'first-archive').iterdir():
    if p.is_file():shutil.copyfile(p,failure/p.name)
for label in ['java21','java25']:
    for name in ['build.json','reports.tar.gz']:shutil.copyfile(WORK/label/name,DEST/(label+'-'+name))
comparison={};artifacts={}
for label,path in [('baseline',WORK/'baseline.jar'),('java21',WORK/'java21/plugin.jar'),('java25',WORK/'java25/plugin.jar')]:
    with zipfile.ZipFile(path) as jar:entries={n:hashlib.sha256(jar.read(n)).hexdigest() for n in jar.namelist() if not n.endswith('/')}
    artifacts[label]=dict(sha256=sha(path),entries=entries)
    if label!='baseline':
        previous=artifacts['baseline']['entries']
        comparison[label]=dict(changed=sorted(n for n in entries.keys()&previous.keys() if entries[n]!=previous[n]),
            added=sorted(entries.keys()-previous.keys()),removed=sorted(previous.keys()-entries.keys()))
(DEST/'artifacts.json').write_text(json.dumps(artifacts,indent=2)+'\n')
(DEST/'artifact-comparison.json').write_text(json.dumps(comparison,indent=2)+'\n')
for label in ['baseline','paper','folia']:
    source=WORK/(label+'-runtime');target=DEST/(label+'-runtime');target.mkdir()
    result=json.loads((WORK/(label+'-runtime.json')).read_text())
    for server in result['servers'].values():shutil.copyfile(source/server['log_file'],target/server['log_file'])
    for p in source.rglob('*.state'):
        out=target/p.relative_to(source);out.parent.mkdir(parents=True,exist_ok=True);shutil.copyfile(p,out)
    for backend in ['hub_a','hub_b']:
        assert 'allow-real-settlement: false' in (source/backend/'plugins/StarGenesis/config.yml').read_text()
        assert not list((source/backend/'plugins/StarGenesis/protocol-relay/outbox').glob('*.bin'))
shutil.copyfile(ROOT/'docs/evidence/p11/codec-sharing-20261129/reviewers/protocol_review.py',DEST/'protocol_review.py')
scripts=set()
def capture_script(name):
    if name in scripts:return
    scripts.add(name);source=ROOT/'scripts'/name;target=DEST/'runtime-scripts'/name
    target.parent.mkdir(parents=True,exist_ok=True);shutil.copyfile(source,target)
    for dependency in re.findall(r"from ['\"]\./([^'\"]+\.mjs)['\"]",source.read_text()):capture_script(dependency)
capture_script('protocol_proxy_smoke.mjs')
processes=[]
first=json.loads((failure/'archive-command.json').read_text())
assert first['exit_code']==1 and not Path('/proc',str(first['pid'])).exists()
processes.append(dict(record='first-archive/archive-command.json',pid=first['pid'],exit_code=1,exited=True))
for p in sorted(DEST.glob('*-command.json')):
    row=json.loads(p.read_text());assert row['exit_code']==(1 if p.name=='baseline-runtime-command.json' else 0)
    assert not Path('/proc',str(row['pid'])).exists()
    processes.append(dict(record=p.name,pid=row['pid'],exit_code=row['exit_code'],exited=True))
for label in ['baseline','paper','folia']:
    for name,row in json.loads((DEST/(label+'-runtime.json')).read_text())['servers'].items():
        assert row['exit_code']==0 and not Path('/proc',str(row['pid'])).exists()
        processes.append(dict(record=label+'/'+name,pid=row['pid'],exit_code=0,exited=True))
(DEST/'processes.json').write_text(json.dumps(processes,indent=2)+'\n')
manifest={str(p.relative_to(DEST)):sha(p) for p in sorted(DEST.rglob('*')) if p.is_file()}
(DEST/'manifest.json').write_text(json.dumps(manifest,indent=2)+'\n')
print(json.dumps(dict(files=len(manifest),processes=len(processes),directory=str(DEST))))
