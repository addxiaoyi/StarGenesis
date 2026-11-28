import hashlib,json,os,re,shutil,tarfile,zipfile
from pathlib import Path
from run import WORK,ROOT
DEST=ROOT/'docs/evidence/p11/design-codec-allocation-20261128'
DEST.mkdir()
for name in ['baseline/source','source','inputs','baseline-results-v2','java21-results','java25-results','first-corpus']:
 shutil.copytree(WORK/name,DEST/name)
for path in WORK.iterdir():
 if path.is_file() and path.suffix in ['.json','.log','.py','.java','.diff','.txt'] and not path.name.startswith(('archive-command','archive.log','audit-command','audit.log')):
  shutil.copyfile(path,DEST/path.name)
shutil.copyfile(WORK/'baseline/source-hashes.json',DEST/'baseline/source-hashes.json')
artifacts={}
for label in ['baseline','java21','java25']:
 directory=DEST/label;directory.mkdir(exist_ok=True)
 path=WORK/label/'plugin.jar'
 with zipfile.ZipFile(path) as jar:entries={n:hashlib.sha256(jar.read(n)).hexdigest() for n in sorted(jar.namelist()) if not n.endswith('/')}
 info={'sha256':hashlib.sha256(path.read_bytes()).hexdigest(),'bytes':path.stat().st_size,'entries':entries}
 artifacts[label]=info
 if label!='baseline':
  shutil.copyfile(WORK/label/'build.json',directory/'build.json')
  with tarfile.open(WORK/label/'reports.tar.gz') as archive:
   for member in archive.getmembers():
    if member.isfile() and member.name.endswith('.xml'):
     parts=Path(member.name).parts
     target=directory/'reports'/parts[0]/parts[-1];target.parent.mkdir(parents=True,exist_ok=True)
     target.write_bytes(archive.extractfile(member).read())
comparison={}
base=artifacts['baseline']['entries'];current=artifacts['java21']['entries']
comparison={'changed':[n for n in current if n in base and current[n]!=base[n]],'added':sorted(current.keys()-base.keys()),'removed':sorted(base.keys()-current.keys())}
(DEST/'artifacts.json').write_text(json.dumps(artifacts,indent=2)+'\n')
(DEST/'artifact-comparison.json').write_text(json.dumps(comparison,indent=2)+'\n')
processes=[]
for path in sorted(DEST.glob('*-command.json')):
 record=json.loads(path.read_text());pid=record['pid']
 try:os.kill(pid,0);alive=True
 except ProcessLookupError:alive=False
 assert not alive,(path.name,pid)
 assert 'exit_code' in record,path.name
 processes.append({'record':path.name,'pid':pid,'exited':True,'exit_code':record['exit_code']})
(DEST/'processes.json').write_text(json.dumps(processes,indent=2)+'\n')
manifest={str(p.relative_to(DEST)):hashlib.sha256(p.read_bytes()).hexdigest() for p in sorted(DEST.rglob('*')) if p.is_file()}
(DEST/'manifest.json').write_text(json.dumps(manifest,indent=2)+'\n')
print(json.dumps({'payload_files':len(manifest),'processes':len(processes),'artifact_comparison':comparison}))
