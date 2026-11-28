import datetime,hashlib,json,os,shutil,subprocess,tarfile
from pathlib import Path
root=Path(__file__).resolve().parent
repo=Path.cwd(); dest=repo/'docs/evidence/p5/shared-ecology-query-20261128'
assert not dest.exists();dest.mkdir()
def copy(source,target):
 target.parent.mkdir(parents=True,exist_ok=True);shutil.copyfile(source,target)
for file in root.iterdir():
 if file.is_file() and file.suffix in ['.json','.log','.py','.javap']:copy(file,dest/file.name)
for name in ['fixtures','parity']:
 for file in (root/name).rglob('*'):
  if file.is_file() and 'data' not in file.relative_to(root/name).parts:copy(file,dest/file.relative_to(root))
for name in ['baseline-paper-runtime','runtime-paper','runtime-folia']:
 for item in ['commands.log','server.log']:
  copy(root/name/item,dest/name/item)
 for file in (root/name/'checkpoints').glob('*.eco'):copy(file,dest/name/'checkpoints'/file.name)
for label in ['java21','java25']:
 for file in ['build.json','verify.log']:copy(root/label/file,dest/label/file)
 with tarfile.open(root/label/'reports.tar.gz') as archive:
  for member in archive.getmembers():
   if not member.isfile():continue
   path=Path(member.name)
   assert not path.is_absolute() and '..' not in path.parts
   output=dest/label/'reports'/path
   if output.suffix=='.txt':output=output.with_suffix('.log')
   output.parent.mkdir(parents=True,exist_ok=True)
   output.write_bytes(archive.extractfile(member).read())
sources=['stargenesis-paper/src/main/java/dev/stargenesis/paper/SharedEcologyCommands.java',
 'stargenesis-paper/src/main/java/dev/stargenesis/paper/SharedEcologyMenu.java',
 'stargenesis-paper/src/test/java/dev/stargenesis/paper/SharedEcologyQueryTest.java',
 'scripts/fixtures/SharedEcologyQueryProbe.java','scripts/shared_ecology_recovery_smoke.mjs']
for path in sources:copy(repo/path,dest/'source'/path)
pids=[]
for path in root.glob('*command*.json'):
 data=json.loads(path.read_text())
 records=data if isinstance(data,list) else [data]
 for record in records:
  if 'pid' in record:pids.append({'source':path.name,'pid':record['pid'],'exit_code':record['exit_code']})
for kind,path in [('baseline','baseline-paper-result.json'),('paper','paper-result.json'),('folia','folia-result.json')]:
 for run in json.loads((root/path).read_text())['lifecycles']:pids.append({'source':path,'pid':run['pid'],'exit_code':run['exit_code'],'signal':run['signal']})
assert len({p['pid'] for p in pids})==len(pids)
for p in pids:p['present']=Path('/proc',str(p['pid'])).exists()
assert all(not p['present'] for p in pids)
processes={'checked_utc':datetime.datetime.now(datetime.timezone.utc).isoformat(),'count':len(pids),'processes':pids}
(dest/'process-exits.json').write_text(json.dumps(processes,indent=2)+'\n')
files={str(p.relative_to(dest)):hashlib.sha256(p.read_bytes()).hexdigest() for p in sorted(dest.rglob('*')) if p.is_file()}
(dest/'inventory.json').write_text(json.dumps({'files':files},indent=2)+'\n')
manifest={'phase':'P5 shared ecology current status and query allocation','created_utc':datetime.datetime.now(datetime.timezone.utc).isoformat(),
 'base_commit':json.loads((root/'base.json').read_text())['commit'],'new_java_tests':3,'focused_tests':48,
 'builds':{label:json.loads((root/label/'build.json').read_text()) for label in ['java21','java25']},
 'python_tests':32,'module_boundaries':'passed','baseline_menu_failure':'Observed tick 1 after another member committed tick 2; original failure retained.',
 'independent_review':json.loads((root/'independent-review.json').read_text()),'measurements':json.loads((root/'measurements.json').read_text()),
 'jar_comparison':json.loads((root/'jar-comparison.json').read_text()),'recorded_processes_exited':len(pids),'files':len(files),
 'inventory_sha256':hashlib.sha256((dest/'inventory.json').read_bytes()).hexdigest(),
 'scope':'Three offline non-OP clients per server, Java 21 Paper/Folia, 30 seconds denied writes each, four owned JVM SIGKILLs and one clean exit each. No optional admission/storage-path matrix rerun, no cluster/Node suite/long benchmark rerun. Query diagnostics are shared-host process measurements. External acceptance remains open; real settlement disabled.'}
dest.with_suffix('.json').write_text(json.dumps(manifest,ensure_ascii=False,indent=2)+'\n')
print(json.dumps({'archive':str(dest),'files':len(files),'processes':len(pids)},indent=2))
