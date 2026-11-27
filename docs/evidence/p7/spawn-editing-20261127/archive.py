from pathlib import Path
from datetime import datetime,timezone
import hashlib,json,re,shutil,subprocess,sys,zipfile
repo=Path.cwd();work=repo/'.work/arena-spawns-20261127';dest=repo/'docs/evidence/p7/spawn-editing-20261127';dest.mkdir(parents=True,exist_ok=True)
def sha(p):return hashlib.sha256(p.read_bytes()).hexdigest()
def copy(p,name):
 target=dest/name;target.parent.mkdir(parents=True,exist_ok=True);shutil.copy2(p,target)
sources=subprocess.check_output(['git','diff','HEAD','--name-only'],text=True).splitlines()+subprocess.check_output(['git','ls-files','--others','--exclude-standard'],text=True).splitlines()+[
 'scripts/server_benchmark.mjs','scripts/protocol_proxy_smoke_helpers.mjs','scripts/arena_review_sign.mjs','scripts/check_boundaries.py',
 'stargenesis-design/src/main/java/dev/stargenesis/design/ArenaRulesetEditorSession.java',
 'stargenesis-design/src/main/java/dev/stargenesis/design/ArenaRuleset.java',
 'stargenesis-design/src/main/java/dev/stargenesis/design/ArenaRulesetValidator.java',
 'stargenesis-design/src/main/java/dev/stargenesis/design/DesignCodec.java',
 'stargenesis-design/src/main/resources/examples/arena_ruleset-v2.json',
 'stargenesis-paper/src/main/java/dev/stargenesis/paper/PlayerStateStore.java',
 'stargenesis-paper/src/main/java/dev/stargenesis/paper/PlayerStateFileStore.java',
 'stargenesis-paper/src/main/java/dev/stargenesis/paper/PublishedDesignStore.java',
 'stargenesis-paper/src/main/java/dev/stargenesis/paper/ArenaReviewQueue.java',
 'stargenesis-paper/src/main/java/dev/stargenesis/paper/ArenaRoomCheckpointCodec.java',
 'stargenesis-paper/src/main/java/dev/stargenesis/paper/ArenaMatchService.java',
 'stargenesis-sim/src/main/java/dev/stargenesis/sim/ArenaMatchWorld.java']
for name in sorted(set(sources)):
 if not name.startswith('docs/evidence/') and (repo/name).is_file():copy(repo/name,'source/'+name)
for p in work.glob('*.log'):
 if '-worker.' not in p.name:copy(p,p.name)
for old,new in [('review_spawns.py','review_spawns.py'),('run_runtime.py','runtime-launcher.py'),('archive.py','archive.py')]:copy(work/old,new)
builds={};pids=set();attempts=[];runtime=[]
for j in [21,25]:
 log=(work/f'java{j}-verify.log').read_text();assert 'BUILD SUCCESS' in log
 counts=dict(zip(['tests','failures','errors','skipped'],map(sum,zip(*[tuple(map(int,m)) for m in re.findall(r'Tests run: (\d+), Failures: (\d+), Errors: (\d+), Skipped: (\d+).* -- in ',log)]))))
 assert counts==dict(tests=813,failures=0,errors=0,skipped=0)
 signing=(work/f'java{j}-signing.log').read_text();assert '# tests 85' in signing and '# pass 85' in signing and '# fail 0' in signing
 for kind in ['signing','initial-signing']:
  pids.update(map(int,re.findall(r'"(?:pid|processPid|failedPid)"\s*:\s*(\d+)',(work/f'java{j}-{kind}.log').read_text())))
 with zipfile.ZipFile(work/f'java{j}.jar') as new,zipfile.ZipFile(repo/f'.work/arena-roster-20261127/java{j}.jar') as old:
  ns=set(new.namelist());os=set(old.namelist());changed=[n for n in sorted(ns|os) if n not in ns or n not in os or new.read(n)!=old.read(n)]
 assert all(n.startswith('dev/stargenesis/paper/') and n.endswith('.class') for n in changed)
 builds[str(j)]=dict(counts=counts,plugin_sha256=sha(work/f'java{j}.jar'),initial_plugin_sha256=sha(work/f'java{j}-initial.jar'),signing_and_interoperability=85,changed_jar_entries=changed)
assert sha(repo/'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar')==builds['21']['plugin_sha256']
assert '# pass 50' in (work/'node.log').read_text() and '# fail 0' in (work/'node.log').read_text()
assert re.search(r'Ran 18 tests.*\n\nOK',(work/'python.log').read_text(),re.S)
assert (work/'boundaries.log').read_text().startswith('PASS:')
for kind in ['paper','folia']:
 workers=sorted(work.glob(f'{kind}-*-worker.json'));chosen=None
 for path in workers:
  worker=json.loads(path.read_text());name=path.name.removesuffix('-worker.json');run=work/name
  result=json.loads((work/f'{name}.json').read_text());pids.add(worker['worker_pid'])
  assert result['lifecycle']=='completed' and not result.get('cleanup_error')
  for life in result['lifecycles']:
   pids.add(life['pid']);assert life['exit_code']==0 or life['signal']=='SIGKILL'
  record=dict(name=name,passed=result['passed'],checks=len(result['checks']),exit_code=worker['exit_code'],error=result.get('error'),plugin_sha256=result['plugin_sha256'])
  attempts.append(record)
  if result['passed'] and result['plugin_sha256']==builds['21']['plugin_sha256']:chosen=(name,result,worker)
 assert chosen is not None,kind
 for path in workers:
  name=path.name.removesuffix('-worker.json');run=work/name;prefix=kind if name==chosen[0] else 'attempts/'+name
  result=json.loads((work/f'{name}.json').read_text())
  for suffix,filename in [('.json','result.json'),('-worker.json','worker.json'),('-worker.log','worker.log'),('-script.mjs','runtime-script.mjs')]:copy(work/f'{name}{suffix}',prefix+'/'+filename)
  for filename in ['server.log','commands.log','published.json','approval.decision','published-room.match']:
   if (run/filename).exists():copy(run/filename,prefix+'/'+filename)
  for folder in ['checkpoints','fixtures']:
   for p in (run/folder).rglob('*'):
    if p.is_file():copy(p,prefix+'/'+str(p.relative_to(run)))
  copy(run/'ops.json',prefix+'/ops.json');copy(run/'plugins/StarGenesis/config.yml',prefix+'/config.yml')
  assert sha(work/f'{name}-script.mjs')==result['script_sha256']
  assert sha(run/'server.log')==result['server_log_sha256'] and sha(run/'commands.log')==result['command_log_sha256']
 runtime.append(dict(kind=kind,attempt=chosen[0],checks=len(chosen[1]['checks']),passed=True,command=chosen[2]['command']))
subprocess.run(['python3',str(dest/'review_spawns.py')],check=True)
for record in runtime:record['independent_review']=json.loads((dest/record['kind']/'independent-review.json').read_text())
active=[pid for pid in sorted(pids) if Path(f'/proc/{pid}').exists()];assert not active,active
summary=dict(phase='P7 full arena team and spawn editing',checked_at=datetime.now(timezone.utc).isoformat(),base_commit=subprocess.check_output(['git','rev-parse','HEAD'],text=True).strip(),new_java_tests=7,targeted_tests=12,
 changes=['Create, move and remove named team spawn slots through bounded player commands, with renumbering and undo.',
 'Paginated dynamic map palette covers all existing slots and each next appendable slot; selecting an existing spawn centers its map cell.',
 'Navigation and tool choice retain preview and do not write storage; mutations recheck the latest published ACL.',
 'Preview feedback is emitted only after its checkpoint commits, so failed writes cannot announce a saveable preview.'],
 compatibility='No design/checkpoint/wire-format change. Existing defaults and structural/preview validation behavior remain; saved maps still require at most 64 total slots.',
 builds=builds,node_tests=50,python_auditor_tests=18,module_boundaries='passed',runtime=runtime,attempts=attempts,
 development_verification='Initial dual-JDK build and signing checks passed. Runtime exposed preview feedback before persistence; final source moves feedback after commit and repeats both builds/signing and the full runtime scenario. A harness UI assertion was also corrected to await the inventory update.',
 cleanup=dict(observed_pids=sorted(pids),all_observed_processes_exited=True),
 scope=['Shared Linux host; two non-operator offline players and one offline operator reviewer per server.',
 '64 slots are created by real draft commands and edited through the actual second palette page; no synthetic state injection.',
 'POSIX read/write faults, a SIGKILL of each final test JVM, exact saved/draft recovery and undo, pinned ephemeral reviewer approval, public room creation and all eight roster pages.',
 'Independent Python checks every final-run captured editor envelope and canonical design hash, reviewer signature and decision envelope, published room state hash and exact roster output.'],
 limitations=['No 64-human-player, physical power-loss, external identity/key-custody, cluster takeover or target-hardware performance acceptance.',
 'Drafts can temporarily exceed unit/work budgets or overlap across teams; full preview/save validation prevents publication of these drafts.',
 'P9 still lacks a published atomic two-nation/domain-bound provider. Real settlement remains disabled; P1–P11 are not all accepted.'],
 commands=dict(maven="JAVA_HOME=<jdk> PATH=<jdk>/bin:$PATH MAVEN_OPTS='-Xmx384m -XX:ActiveProcessorCount=2' sh mvnw -B -ntp '-DargLine=-Xmx192m -XX:ActiveProcessorCount=2' clean verify",
 signing='SGDESIGN_JAVA=<jdk>/bin/java SGDESIGN_VALIDATOR_JAR=<frozen-jar> node --test scripts/design_exchange_interop.test.mjs scripts/organization_signer.test.mjs',
 node='node --test scripts/server_benchmark.test.mjs scripts/protocol_proxy_smoke_helpers.test.mjs scripts/arena_review_sign.test.mjs scripts/design_exchange.test.mjs',
 python="python3 -m unittest discover -s scripts -p 'test_audit_*.py'",boundaries='python3 scripts/check_boundaries.py',independent_review='python3 docs/evidence/p7/spawn-editing-20261127/review_spawns.py'))
summary['files']={str(p.relative_to(dest)):sha(p) for p in sorted(dest.rglob('*')) if p.is_file() and '__pycache__' not in p.parts}
dest.with_suffix('.json').write_text(json.dumps(summary,indent=2,ensure_ascii=False)+'\n')
print(json.dumps(dict(files=len(summary['files']),runtime_checks=sum(r['checks'] for r in runtime),all_observed_processes_exited=True)))
