import hashlib,json,os,shutil,tarfile,zipfile
from pathlib import Path
from run import WORK,ROOT
DEST=ROOT/'docs/evidence/p11/design-validation-allocation-20261128';DEST.mkdir()
# Preserve both complete frozen snapshots compactly, retaining the baseline commit and exact diff.
for label in ['baseline','candidate']:
 src=WORK/'baseline/source' if label=='baseline' else WORK/'source'
 with tarfile.open(DEST/(label+'-source.tar.gz'),'w:gz') as archive:
  for p in sorted(src.rglob('*')):
   if p.is_file():archive.add(p,arcname=str(p.relative_to(src)))
 source_hash=WORK/'baseline/source-hashes.json' if label=='baseline' else WORK/'source-hashes.json'
 shutil.copyfile(source_hash,DEST/(label+'-source-hashes.json'))
for name in ['inputs','baseline-results','java21-results','java25-results']:
 with tarfile.open(DEST/(name+'.tar.gz'),'w:gz') as archive:
  for p in sorted((WORK/name).rglob('*')):
   if p.is_file():archive.add(p,arcname=str(p.relative_to(WORK/name)))
for p in WORK.iterdir():
 if p.is_file() and p.suffix in ['.json','.log','.py','.java','.patch','.gz','.txt']:
  if p.name in ['profile-export.log','archive-command.json','archive.log','source-hashes.json']:continue
  shutil.copyfile(p,DEST/p.name)
artifacts={}
for label in ['baseline','java21','java25']:
 path=WORK/label/'plugin.jar'
 with zipfile.ZipFile(path) as jar:entries={n:hashlib.sha256(jar.read(n)).hexdigest() for n in sorted(jar.namelist()) if not n.endswith('/')}
 artifacts[label]={'sha256':hashlib.sha256(path.read_bytes()).hexdigest(),'bytes':path.stat().st_size,'entries':entries}
 if label!='baseline':
  shutil.copyfile(WORK/label/'build.json',DEST/(label+'-build.json'))
  shutil.copyfile(WORK/label/'reports.tar.gz',DEST/(label+'-reports.tar.gz'))
(DEST/'artifacts.json').write_text(json.dumps(artifacts,indent=2)+'\n')
base=artifacts['baseline']['entries'];current=artifacts['java21']['entries']
comparison={'changed':sorted(n for n in current if n in base and current[n]!=base[n]),'added':sorted(current.keys()-base.keys()),'removed':sorted(base.keys()-current.keys())}
(DEST/'artifact-comparison.json').write_text(json.dumps(comparison,indent=2)+'\n')
processes=[]
for p in sorted(DEST.glob('*-command.json')):
 info=json.loads(p.read_text());assert 'exit_code' in info,p
 try:os.kill(info['pid'],0);alive=True
 except ProcessLookupError:alive=False
 assert not alive,p
 processes.append({'record':p.name,'pid':info['pid'],'exit_code':info['exit_code'],'exited':True})
(DEST/'processes.json').write_text(json.dumps(processes,indent=2)+'\n')
manifest={str(p.relative_to(DEST)):hashlib.sha256(p.read_bytes()).hexdigest() for p in sorted(DEST.rglob('*')) if p.is_file()}
(DEST/'manifest.json').write_text(json.dumps(manifest,indent=2)+'\n')
print(json.dumps({'payload_files':len(manifest),'recorded_processes':len(processes),'artifact_comparison':comparison}))
