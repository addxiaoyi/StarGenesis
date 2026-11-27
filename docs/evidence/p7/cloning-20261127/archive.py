from pathlib import Path
from datetime import datetime,timezone
import hashlib,json,re,shutil,subprocess,zipfile
repo=Path.cwd();work=repo/'.work/arena-clone-20261127';dest=repo/'docs/evidence/p7/cloning-20261127';dest.mkdir(parents=True,exist_ok=True)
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
 'stargenesis-design/src/main/resources/examples/arena_ruleset.json',
 'stargenesis-paper/src/main/java/dev/stargenesis/paper/ArenaEditService.java',
 'stargenesis-api/src/main/java/dev/stargenesis/api/design/DesignMetadata.java',
 'stargenesis-api/src/main/java/dev/stargenesis/api/design/DesignPermissions.java',
 'stargenesis-paper/src/main/java/dev/stargenesis/paper/PlayerStateStore.java',
 'stargenesis-paper/src/main/java/dev/stargenesis/paper/PlayerStateFileStore.java',
 'stargenesis-paper/src/main/java/dev/stargenesis/paper/BoundedFileReader.java',
 'stargenesis-paper/src/main/java/dev/stargenesis/paper/ArenaReviewQueue.java']
for name in sorted(set(sources)):
 if not name.startswith('docs/evidence/') and (repo/name).is_file():copy(repo/name,'source/'+name)
for path in work.glob('*.log'):
 if '-worker.' not in path.name:copy(path,path.name)
for old,new in [('review_clone.py','review_clone.py'),('run_runtime.py','runtime-launcher.py'),('archive.py','archive.py')]:copy(work/old,new)
builds={};pids=set();attempts=[];runtime=[]
for j in [21,25]:
 log=(work/f'java{j}-verify.log').read_text();assert 'BUILD SUCCESS' in log
 counts=dict(zip(['tests','failures','errors','skipped'],map(sum,zip(*[tuple(map(int,m)) for m in re.findall(r'Tests run: (\d+), Failures: (\d+), Errors: (\d+), Skipped: (\d+).* -- in ',log)]))))
 assert counts==dict(tests=843,failures=0,errors=0,skipped=0)
 signing=(work/f'java{j}-signing.log').read_text();assert '# tests 85' in signing and '# pass 85' in signing and '# fail 0' in signing
 pids.update(map(int,re.findall(r'"(?:pid|processPid|failedPid)"\s*:\s*(\d+)',signing)))
 with zipfile.ZipFile(work/f'java{j}-final.jar') as new,zipfile.ZipFile(repo/f'.work/arena-catalog-20261127/java{j}.jar') as old:
  ns=set(new.namelist());os=set(old.namelist());changed=[n for n in sorted(ns|os) if n not in ns or n not in os or new.read(n)!=old.read(n)]
 assert all((n.startswith('dev/stargenesis/paper/') or n=='dev/stargenesis/design/ArenaRulesetEditorSession.class') and n.endswith('.class') for n in changed)
 builds[str(j)]=dict(counts=counts,plugin_sha256=sha(work/f'java{j}-final.jar'),signing_and_interoperability=85,changed_jar_entries=changed)
assert sha(repo/'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar')==builds['21']['plugin_sha256']
assert '# pass 50' in (work/'node.log').read_text() and '# fail 0' in (work/'node.log').read_text()
assert re.search(r'Ran 18 tests.*\n\nOK',(work/'python.log').read_text(),re.S)
assert (work/'boundaries.log').read_text().startswith('PASS:')
for kind in ['paper','folia']:
 workers=sorted(work.glob(f'{kind}-*-worker.json'));chosen=None
 for path in workers:
  worker=json.loads(path.read_text());name=path.name.removesuffix('-worker.json');result=json.loads((work/f'{name}.json').read_text())
  pids.add(worker['worker_pid'])
  assert result['lifecycle']=='completed' and not result.get('cleanup_error')
  for life in result['lifecycles']:pids.add(life['pid']);assert life['exit_code']==0 or life['signal']=='SIGKILL'
  attempts.append(dict(name=name,passed=result['passed'],checks=len(result['checks']),exit_code=worker['exit_code'],error=result.get('error'),plugin_sha256=result['plugin_sha256']))
  if result['passed'] and result['plugin_sha256']==builds['21']['plugin_sha256']:chosen=(name,result,worker)
 assert chosen is not None,kind
 for path in workers:
  name=path.name.removesuffix('-worker.json');run=work/name;prefix=kind if name==chosen[0] else 'attempts/'+name
  result=json.loads((work/f'{name}.json').read_text())
  for suffix,filename in [('.json','result.json'),('-worker.json','worker.json'),('-worker.log','worker.log'),('-script.mjs','runtime-script.mjs')]:copy(work/f'{name}{suffix}',prefix+'/'+filename)
  for filename in ['server.log','commands.log','ops.json']:copy(run/filename,prefix+'/'+filename)
  copy(run/'plugins/StarGenesis/config.yml',prefix+'/config.yml')
  folders=['checkpoints','fixtures']
  for folder in folders:
   for p in (run/folder).rglob('*'):
    if p.is_file():copy(p,prefix+'/'+str(p.relative_to(run)))
  assert sha(work/f'{name}-script.mjs')==result['script_sha256']
  assert sha(run/'server.log')==result['server_log_sha256'] and sha(run/'commands.log')==result['command_log_sha256']
 runtime.append(dict(kind=kind,attempt=chosen[0],checks=len(chosen[1]['checks']),passed=True,command=chosen[2]['command']))
subprocess.run(['python3',str(dest/'review_clone.py')],check=True)
for record in runtime:record['independent_review']=json.loads((dest/record['kind']/'independent-review.json').read_text())
active=[pid for pid in sorted(pids) if Path(f'/proc/{pid}').exists()];assert not active,active
preliminary={}
for j in [21,25]:
 with zipfile.ZipFile(work/f'java{j}-final.jar') as final,zipfile.ZipFile(work/f'java{j}-before-ui.jar') as before:
  assert set(final.namelist())==set(before.namelist())
  changes=[name for name in final.namelist() if final.read(name)!=before.read(name)]
 assert changes==['dev/stargenesis/paper/ArenaRulesetMenu.class'],changes
 preliminary[str(j)]=dict(plugin_sha256=sha(work/f'java{j}-before-ui.jar'),counts=dict(tests=843,failures=0,errors=0,skipped=0),final_jar_differences=changes)
old_signing=(work/'java21-before-ui-signing.log').read_text();assert '# pass 85' in old_signing and '# fail 0' in old_signing
pids.update(map(int,re.findall(r'"(?:pid|processPid|failedPid)"\s*:\s*(\d+)',old_signing)))
assert not [pid for pid in pids if Path(f'/proc/{pid}').exists()]
copy(work/'before-ui/ArenaRulesetMenu.java','preliminary/ArenaRulesetMenu.java')
summary=dict(phase='P7 exact published arena cloning to private personal drafts',checked_at=datetime.now(timezone.utc).isoformat(),
 base_commit=subprocess.check_output(['git','rev-parse','HEAD'],text=True).strip(),new_java_tests=12,targeted_tests=35,
 changes=['Confirm copying an exact public, cloneable release to a private personal arena draft, retaining full map and victory rules and pinning source ID/version/hash.',
 'Preserve the external saved design until preview/save; keep original source identity and bytes untouched, reset editor grants on the copy, and require signed review for publication.',
 'Choose a personal version newer than local/published personal saves; recheck source hash/license, original player bytes and displayed version on confirmation, including concurrent collaborator publications.',
 'Expose exact clone suggestions in the catalog and document immutable historical permissions in sharing controls; legacy copies require explicit map upgrade.',
 'Verify source hashes at the core arena clone boundary, rejecting tampered in-memory objects with stale provenance.'],
 compatibility='Existing design/checkpoint formats and budgets remain unchanged. Both exact publicRead and allowClone are required for the player entry. Later permission changes do not revoke historical published clone licenses. Pending confirmations are not persisted.',
 builds=builds,preliminary_builds=preliminary,node_tests=50,python_auditor_tests=18,module_boundaries='passed',runtime=runtime,attempts=attempts,
 development_verification='Twelve new tests and 35 targeted tests passed first run. The initial Paper harness compared JSON dependency property order and incorrectly rejected a correctly published clone; field-value comparison fixes the harness. Sharing-control text was also clarified, and both final JDK builds/signing checks plus both final runtimes passed. The preliminary result and exact earlier menu source are retained.',
 cleanup=dict(observed_pids=sorted(pids),all_observed_processes_exited=True),
 scope=['Shared Linux host; three non-operator offline players and one offline operator reviewer per server.',
 'Ten actual signed publications per final run include independent copied designs, author vs collaborator submitters, current/private/read-only/historical licenses, and concurrent personal publication.',
 'Real menu confirmation/cancel, stale draft/saved bytes, source/player read faults, player write faults, revoked collaborative saves, owned-JVM SIGKILL recovery, undo and schema-1 copy/upgrade.',
 'Independent Python validates every final-run checkpoint envelope/design hash, exact provenance, all ten signed decisions and matching published versions; counterpart records, releases and catalog views match between servers.'],
 limitations=['No human usability, production identity/key custody, physical power-loss, cluster takeover or target-hardware performance acceptance.',
 'Cloning uses the existing single personal arena slot. Confirmation replaces its draft/undo, preserving saved content until explicit save; publication after confirmation can still cause an immutable version conflict.',
 'P9 still lacks a published atomic two-nation/domain-bound provider. Real settlement remains disabled and P1–P11 are not all accepted.'],
 commands=dict(maven="JAVA_HOME=<jdk> PATH=<jdk>/bin:$PATH MAVEN_OPTS='-Xmx384m -XX:ActiveProcessorCount=2' sh mvnw -B -ntp '-DargLine=-Xmx192m -XX:ActiveProcessorCount=2' clean verify",
 signing='SGDESIGN_JAVA=<jdk>/bin/java SGDESIGN_VALIDATOR_JAR=<frozen-jar> node --test scripts/design_exchange_interop.test.mjs scripts/organization_signer.test.mjs',
 node='node --test scripts/server_benchmark.test.mjs scripts/protocol_proxy_smoke_helpers.test.mjs scripts/arena_review_sign.test.mjs scripts/design_exchange.test.mjs',
 python="python3 -m unittest discover -s scripts -p 'test_audit_*.py'",boundaries='python3 scripts/check_boundaries.py',
 independent_review='python3 docs/evidence/p7/cloning-20261127/review_clone.py'))
summary['files']={str(p.relative_to(dest)):sha(p) for p in sorted(dest.rglob('*')) if p.is_file() and '__pycache__' not in p.parts}
dest.with_suffix('.json').write_text(json.dumps(summary,indent=2,ensure_ascii=False)+'\n')
print(json.dumps(dict(files=len(summary['files']),runtime_checks=sum(r['checks'] for r in runtime),all_observed_processes_exited=True)))
