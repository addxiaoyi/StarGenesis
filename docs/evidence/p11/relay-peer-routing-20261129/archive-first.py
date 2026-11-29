import hashlib,json,tarfile
from pathlib import Path
from run import WORK
old=WORK.parent
assert json.loads((old/'benchmark-command.json').read_text())['exit_code']==0
assert json.loads((old/'paper-protocol-runtime-command.json').read_text())['exit_code']==0
processes=[]
for directory in [old,old/'first-build',old/'second-build']:
 for path in directory.glob('*-command.json'):
  data=json.loads(path.read_text());assert 'exit_code' in data and not Path('/proc',str(data['pid'])).exists(),path
  processes.append(dict(record=str(path.relative_to(old)),pid=data['pid'],exit_code=data['exit_code'],exited=True))
runtime=json.loads((old/'paper-protocol-runtime.json').read_text())
assert runtime['passed'] and len(runtime['checks'])==70 and all(runtime['checks'].values())
for server in runtime['servers'].values():
 assert server['exit_code']==0 and server['signal'] is None and not Path('/proc',str(server['pid'])).exists()
 processes.append(dict(record=server['log_file'],pid=server['pid'],exit_code=0,exited=True))
(old/'first-candidate-processes.json').write_text(json.dumps(processes,indent=2)+'\n')
files=[p for p in old.iterdir() if p.is_file() and p.suffix!='.jar']
for folder in ['first-focused','first-build','second-build']:
 files.extend(p for p in (old/folder).rglob('*') if p.is_file())
for label in ['java21','java25']:
 files.extend(old/label/name for name in ['build.json','reports.tar.gz'])
directory=old/'paper-protocol-runtime'
files.extend(directory.glob('*.log'));files.extend(directory.rglob('*.state'))
manifest={str(p.relative_to(old)):hashlib.sha256(p.read_bytes()).hexdigest() for p in files}
with tarfile.open(WORK/'first-candidate.tar.gz','w:gz') as tar:
 for path in files:tar.add(path,arcname=str(path.relative_to(old)))
(WORK/'first-candidate-manifest.json').write_text(json.dumps(manifest,indent=2)+'\n')
print(json.dumps(dict(files=len(manifest),processes_exited=len(processes),runtime_checks=70,samples=1260),indent=2))
