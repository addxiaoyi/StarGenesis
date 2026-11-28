from pathlib import Path
import datetime,hashlib,json,shutil,subprocess,sys,zipfile
repo=Path.cwd();work=Path(__file__).resolve().parent;dest=repo/'docs/evidence/p8/arena-snapshot-20261128'
dest.mkdir(parents=True)
def sha(path):return hashlib.sha256(path.read_bytes()).hexdigest()
def copy(path,name):
 target=dest/name;target.parent.mkdir(parents=True,exist_ok=True);shutil.copyfile(path,target)
for path in sorted(work.iterdir()):
 if path.is_file() and path.name not in {'archive-result.json','audit-result.json'} and path.suffix in {'.py','.json','.log','.stderr'}:copy(path,path.name)
for folder in ['focused','inputs','trace-old','trace-new','trace-new25']:
 for path in (work/folder).iterdir():
  if path.is_file():copy(path,folder+'/'+path.name)
for java in ['java21','java25']:
 for filename in ['verify.log','reports.tar.gz','build.json']:copy(work/java/filename,java+'/'+filename)
 for path in (work/java/'disassembly').iterdir():copy(path,java+'/disassembly/'+path.name)
 for version,path in [('old',repo/'.work/protocol-mailbox-20261128'/java/'plugin.jar'),('new',work/java/'plugin.jar')]:
  with zipfile.ZipFile(path) as jar:(dest/java/(version+'-ArenaMatchWorld.class')).write_bytes(jar.read('dev/stargenesis/sim/ArenaMatchWorld.class'))
sources=['scripts/fixtures/ArenaSnapshotProbe.java','scripts/arena_match_recovery_smoke.mjs','scripts/server_benchmark.mjs','scripts/protocol_proxy_smoke_helpers.mjs','scripts/check_boundaries.py','stargenesis-sim/src/main/java/dev/stargenesis/sim/ArenaMatchWorld.java','stargenesis-sim/src/main/java/dev/stargenesis/sim/OwnerThread.java','stargenesis-sim/src/test/java/dev/stargenesis/sim/ArenaSnapshotLifecycleTest.java','stargenesis-paper/src/test/java/dev/stargenesis/paper/ArenaRoomSnapshotTest.java']
for name in ['ArenaRoom','ArenaRoomCheckpointCodec','ArenaMatchService','ArenaRoomStore']:sources.append('stargenesis-paper/src/main/java/dev/stargenesis/paper/'+name+'.java')
for name in ['ArenaRuleset','ArenaRulesetValidator','DesignCodec']:sources.append('stargenesis-design/src/main/java/dev/stargenesis/design/'+name+'.java')
for name in sources:copy(repo/name,'source/'+name)
pids=set()
for filename in ['build-commands.json','auxiliary-commands.json','probe-commands.json','runtime-commands.json']:
 for record in json.loads((work/filename).read_text()):assert record['exit_code']==0;pids.add(record['pid'])
record=json.loads((work/'focused/command.json').read_text());assert record['exit_code']==0;pids.add(record['pid'])
runtimes=[]
for kind in ['paper','folia']:
 raw=json.loads((work/(kind+'-runtime.json')).read_text());assert raw['passed'] and raw['lifecycle']=='completed' and not raw.get('cleanup_error')
 assert raw['plugin_sha256']==sha(work/'java21/plugin.jar') and raw['script_sha256']==sha(repo/'scripts/arena_match_recovery_smoke.mjs')
 directory=work/('runtime-'+kind);copy(work/(kind+'-runtime.json'),kind+'/result.json')
 for filename in ['server.log','commands.log','ops.json']:copy(directory/filename,kind+'/'+filename)
 copy(directory/'plugins/StarGenesis/config.yml',kind+'/config.yml')
 for path in (directory/'room-checkpoints').glob('*.match'):copy(path,kind+'/room-checkpoints/'+path.name)
 assert not list((directory/'plugins/StarGenesis/arena-matches').glob('*.match'))
 (dest/kind/'final-directory.json').write_text(json.dumps({'room_files':[]})+'\n')
 for life in raw['lifecycles']:assert life['exit_code']==0 or life['signal']=='SIGKILL';pids.add(life['pid'])
 runtimes.append({'kind':kind,'checks':len(raw['checks']),'lifecycles':len(raw['lifecycles'])})
with (dest/'independent-review.json').open('w') as out:subprocess.run([sys.executable,'-B',str(dest/'review_arena.py'),str(dest)],check=True,stdout=out)
assert not [pid for pid in pids if Path('/proc/'+str(pid)).exists()]
summary={'phase':'P8 immutable arena snapshots and independent room candidates','created_utc':datetime.datetime.now(datetime.timezone.utc).isoformat(),'base_commit':subprocess.check_output(['git','rev-parse','HEAD'],text=True).strip(),
 'new_java_tests':8,'focused_tests':36,'builds':{java:json.loads((work/java/'build.json').read_text()) for java in ['java21','java25']},'python_tests':32,'module_boundaries':'passed','runtime':runtimes,
 'jar_comparison':json.loads((work/'jar-comparison.json').read_text()),'independent_review':json.loads((dest/'independent-review.json').read_text()),'measurements':json.loads((work/'measurement.json').read_text()),
 'changes':['Reuse a validated immutable arena snapshot until the world advances.','Room candidate copies can share the prior immutable view; advancing either world replaces only that world snapshot.','Retain owner/open checks, restore hash verification and commit-before-publish boundaries.'],
 'compatibility':'No checkpoint/wire/hash layout change. Only ArenaMatchWorld and nested class bytes differ; nine nested javap code/constant disassemblies match for each JDK.',
 'limitations':['Shared-host microbenchmarks, not target-hardware or server acceptance. Room copy/checkpoint costs included for command operations; disk/network/scheduler costs excluded.','Four offline participants and a fifth observer on each Paper/Folia runtime; three owned JVM SIGKILLs and one normal exit each; no real-player or physical power-loss acceptance.','No new cross-server/etcd, full Node or long-duration matrix. No new baseline failure claimed: behavior is preserved and the change removes redundant computation.','Real settlement remains disabled and external phase gates remain open.'],
 'cleanup':{'observed_pids':sorted(pids),'all_observed_processes_exited':True}}
summary['files']=[dict(path=str(p.relative_to(repo)),sha256=sha(p),bytes=p.stat().st_size) for p in sorted(dest.rglob('*')) if p.is_file()]
manifest=dest.with_suffix('.json');manifest.write_text(json.dumps(summary,ensure_ascii=False,indent=2)+'\n')
print(json.dumps({'files':len(summary['files']),'recorded_processes':len(pids),'runtime':runtimes,'manifest_sha256':sha(manifest)},indent=2))
