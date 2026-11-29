import datetime,hashlib,json,shutil,subprocess
from pathlib import Path
from run import ROOT,WORK
sha=lambda value:hashlib.sha256(value).hexdigest()
for name,digest in json.loads((WORK/'source-hashes.json').read_text()).items():assert sha((ROOT/name).read_bytes())==digest,name
assert json.loads((WORK/'full-audit.log').read_text())['passed']
dest=ROOT/'docs/evidence/p11/relay-peer-routing-20261129';dest.mkdir()
for path in sorted(WORK.iterdir()):
 if path.is_file() and path.suffix!='.jar' and path.name not in ['archive-command.json','archive.log']:
  shutil.copyfile(path,dest/path.name)
for name in ['runtime-scripts']:
 shutil.copytree(WORK/name,dest/name)
for label in ['java21','java25']:
 (dest/label).mkdir()
 for name in ['build.json','reports.tar.gz']:shutil.copyfile(WORK/label/name,dest/label/name)
patch=subprocess.check_output(['git','diff','--binary','--','stargenesis-paper','scripts'],cwd=ROOT)
for name in subprocess.check_output(['git','ls-files','--others','--exclude-standard','--','stargenesis-paper','scripts'],cwd=ROOT,text=True).splitlines():
 p=subprocess.run(['git','diff','--no-index','--binary','--','/dev/null',name],cwd=ROOT,stdout=subprocess.PIPE);assert p.returncode==1;patch+=p.stdout
(dest/'implementation.patch').write_bytes(patch)
processes=[]
for directory in [WORK,WORK/'first-runtime',WORK/'second-runtime']:
 for path in sorted(directory.glob('*-command.json')):
  if path.name=='archive-command.json':continue
  data=json.loads(path.read_text());assert 'exit_code' in data and not Path('/proc',str(data['pid'])).exists(),path
  processes.append(dict(record=str(path.relative_to(WORK)),pid=data['pid'],exit_code=data['exit_code'],exited=True))
runtime_files={};jvms=0
for path in sorted(WORK.glob('*-runtime.json')):
 result=json.loads(path.read_text());directory=WORK/path.stem
 assert result['passed'] and not result.get('error')
 files=set(directory.glob('*.log'))
 for pattern in ['*.state','factory-v1.checkpoint']:
  files.update(directory.rglob(pattern))
 for folder in ['peer-binding-snapshots','cluster-checkpoints']:
  files.update(p for p in (directory/folder).glob('*') if p.is_file())
 if path.stem=='paper-cluster-runtime':
  files.update((WORK/'paper-cluster-runtime-etcd').glob('*.log'))
  for member in result['cluster_cleanup']['closed']:
   assert not Path('/proc',str(member['pid'])).exists()
   processes.append(dict(record=path.name+'/etcd',pid=member['pid'],exit_code=member['exit_code'],exited=True))
 for server in [*result['servers'].values(),*result.get('intentional_restarts',[])]:
  assert not Path('/proc',str(server['pid'])).exists()
  processes.append(dict(record=path.name+'/'+server['log_file'],pid=server['pid'],exit_code=server['exit_code'],signal=server['signal'],exited=True));jvms+=1
 for backend in ['hub_a','hub_b']:
  assert 'allow-real-settlement: false' in (directory/backend/'plugins/StarGenesis/config.yml').read_text()
 for file in sorted(files):
  relative=file.relative_to(WORK);target=dest/relative;target.parent.mkdir(parents=True,exist_ok=True);shutil.copyfile(file,target)
  runtime_files[str(relative)]=dict(bytes=file.stat().st_size,sha256=sha(file.read_bytes()))
for folder in ['first-runtime','second-runtime']:
 previous=WORK/folder
 for file in sorted(previous.iterdir()):
  if file.is_file():
   out=dest/file.relative_to(WORK);out.parent.mkdir(parents=True,exist_ok=True);shutil.copyfile(file,out)
 for result_file in previous.glob('*-runtime.json'):
  previous_result=json.loads(result_file.read_text());directory=previous/result_file.stem
  files=[*directory.glob('*.log'),*(directory/'peer-binding-snapshots').glob('*')]
  if folder=='second-runtime':files += list(directory.rglob('factory-v1.checkpoint'))
  for file in files:
   if not file.is_file():continue
   out=dest/file.relative_to(WORK);out.parent.mkdir(parents=True,exist_ok=True);shutil.copyfile(file,out)
  for server in previous_result['servers'].values():
   assert not Path('/proc',str(server['pid'])).exists()
   processes.append(dict(record=folder+'/'+server['log_file'],pid=server['pid'],exit_code=server['exit_code'],signal=server['signal'],exited=True));jvms+=1
(dest/'processes.json').write_text(json.dumps(processes,indent=2)+'\n')
(dest/'runtime-files.json').write_text(json.dumps(runtime_files,indent=2)+'\n')
manifest={str(path.relative_to(dest)):sha(path.read_bytes()) for path in sorted(dest.rglob('*')) if path.is_file()}
(dest/'manifest.json').write_text(json.dumps(manifest,indent=2)+'\n')
audit=json.loads((WORK/'full-audit.log').read_text())
report=dict(batch='relay-peer-routing-20261129',created_utc=datetime.datetime.now(datetime.timezone.utc).isoformat(),baseline=json.loads((WORK/'plan.json').read_text())['baseline'],
 files=len(manifest),manifest_sha256=sha((dest/'manifest.json').read_bytes()),artifacts=json.loads((WORK/'artifacts.json').read_text()),
 tests_per_jdk=1573,suites_per_jdk=152,runtime_checks=audit['runtime_checks'],restart_checks=audit['restart_checks'],benchmark=dict(jvms=18,samples=1260),owned_service_jvms=jvms,recorded_processes_exited=len(processes),
 preserved_failures=['first-candidate.tar.gz: first-focused, first-build, second-build and measured single-peer regression','first-runtime: asynchronous observer snapshot race','second-runtime: transient outbox capture race'],
 scope='Bounded route selection followed by the existing full authenticated decoder. Wire formats, expiry, authority, request binding and durable retry policy unchanged. Shared host automatic clients; no whole-server speed, default-heap, human, power-loss, production settlement or release acceptance.')
dest.with_suffix('.json').write_text(json.dumps(report,indent=2)+'\n');print(json.dumps(report,indent=2))
