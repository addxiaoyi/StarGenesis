from pathlib import Path
from datetime import datetime,timezone
import hashlib,json,re,shutil,subprocess
repo=Path.cwd();work=repo/'.work/arena-candidates-20261127';dest=repo/'docs/evidence/p7/candidates-20261127';dest.mkdir(parents=True,exist_ok=True)
def sha(p):return hashlib.sha256(p.read_bytes()).hexdigest()
def copy(p,name):
 target=dest/name;target.parent.mkdir(parents=True,exist_ok=True);shutil.copy2(p,target)
sources=subprocess.check_output(['git','diff','HEAD','--name-only'],text=True).splitlines()+subprocess.check_output(['git','ls-files','--others','--exclude-standard'],text=True).splitlines()+[
 'scripts/server_benchmark.mjs','scripts/protocol_proxy_smoke_helpers.mjs','scripts/arena_review_sign.mjs','scripts/design_exchange.mjs','scripts/check_boundaries.py',
 'stargenesis-design/src/main/java/dev/stargenesis/design/ArenaRulesetEditorSession.java','stargenesis-design/src/main/java/dev/stargenesis/design/ArenaRuleset.java',
 'stargenesis-design/src/main/java/dev/stargenesis/design/ArenaRulesetValidator.java','stargenesis-design/src/main/java/dev/stargenesis/design/DesignCodec.java',
 'stargenesis-design/src/main/resources/examples/arena_ruleset-v2.json','stargenesis-design/src/main/resources/examples/arena_ruleset.json',
 'stargenesis-paper/src/main/java/dev/stargenesis/paper/PublishedDesignStore.java','stargenesis-paper/src/main/java/dev/stargenesis/paper/ArenaReviewTrustFileStore.java']
for name in sorted(set(sources)):
 if not name.startswith('docs/evidence/') and (repo/name).is_file():copy(repo/name,'source/'+name)
for old,new in [('review_candidates.py','review_candidates.py'),('run_runtime.py','runtime-launcher.py'),('run_checks.py','checks-launcher.py'),('archive.py','archive.py')]:copy(work/old,new)
for p in work.glob('*.log'):
 if '-worker.' not in p.name and 'launcher' not in p.name and not p.name.startswith('archive'):copy(p,p.name)
copy(work/'checks-processes.json','checks-processes.json')
pids=set();builds={}
for process in json.loads((work/'checks-processes.json').read_text()):pids.add(process['pid']);assert process['exit_code']==0
for j in [21,25]:
 log=(work/f'java{j}-verify.log').read_text();assert 'BUILD SUCCESS' in log
 counts=dict(zip(['tests','failures','errors','skipped'],map(sum,zip(*[tuple(map(int,m)) for m in re.findall(r'Tests run: (\d+), Failures: (\d+), Errors: (\d+), Skipped: (\d+).* -- in ',log)]))))
 assert counts==dict(tests=860,failures=0,errors=0,skipped=0),counts
 signing=(work/f'java{j}-signing.log').read_text();assert '# tests 85' in signing and '# pass 85' in signing and '# fail 0' in signing
 pids.update(map(int,re.findall(r'"(?:pid|processPid|failedPid)"\s*:\s*(\d+)',signing)))
 builds[str(j)]=dict(counts=counts,plugin_sha256=sha(work/f'java{j}.jar'),signing_and_interoperability=85)
assert sha(repo/'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar')==builds['21']['plugin_sha256']
assert '# pass 50' in (work/'node.log').read_text() and '# fail 0' in (work/'node.log').read_text()
assert re.search(r'Ran 18 tests.*\n\nOK',(work/'python.log').read_text(),re.S)
assert (work/'boundaries.log').read_text().startswith('PASS:')
runtime=[];attempts=[]
for kind in ['paper','folia']:
 for attempt in ['01','02','03','04','05']:
  name=f'{kind}-{attempt}';run=work/name;prefix=kind if attempt=='05' else 'initial/'+name
  worker=json.loads((work/f'{name}-worker.json').read_text());pids.add(worker['worker_pid'])
  assert worker['exit_code']==(0 if attempt=='05' else 1)
  for suffix,filename in [('-worker.json','worker.json'),('-worker.log','worker.log'),('-script.mjs','runtime-script.mjs')]:copy(work/f'{name}{suffix}',prefix+'/'+filename)
  if attempt=='01':
   attempts.append(dict(kind=kind,attempt=attempt,failed_before_server_start=True,reason='Harness supplied PEM text instead of KeyObject to author signingKeyInfo; corrected.'));continue
  result=json.loads((work/f'{name}.json').read_text());assert result['lifecycle']=='completed' and not result.get('cleanup_error')
  pids.add(result['fixture_process']['pid']);assert result['fixture_process']['exit_code']==0
  for life in result['lifecycles']:pids.add(life['pid']);assert life['exit_code']==0
  copy(work/f'{name}.json',prefix+'/result.json')
  for filename in ['server.log','commands.log','ops.json']:copy(run/filename,prefix+'/'+filename)
  copy(run/'plugins/StarGenesis/config.yml',prefix+'/config.yml')
  folders=['checkpoints','fixtures','baseline-pending','queried-pending','collaborative-pending','awaiting-pending','final-pending','baseline-published','final-decisions','final-published']
  if attempt!='05':folders=['checkpoints','fixtures','baseline-pending','queried-pending','collaborative-pending','baseline-published']
  for folder in folders:
   for p in (run/folder).rglob('*'):
    if p.is_file():copy(p,prefix+'/'+str(p.relative_to(run)))
  assert sha(work/f'{name}-script.mjs')==result['script_sha256']
  assert sha(run/'server.log')==result['server_log_sha256'] and sha(run/'commands.log')==result['command_log_sha256']
  if attempt=='05':
   assert result['passed'] and result['plugin_sha256']==builds['21']['plugin_sha256']
   runtime.append(dict(kind=kind,attempt=name,checks=len(result['checks']),queries=len(result['queries']),passed=True,command=worker['command']))
  else:attempts.append(dict(kind=kind,attempt=attempt,error=result['error'],checks_passed=len(result['checks'])))
subprocess.run(['python3',str(dest/'review_candidates.py')],check=True)
for record in runtime:record['independent_review']=json.loads((dest/record['kind']/'independent-review.json').read_text())
active=[pid for pid in sorted(pids) if Path(f'/proc/{pid}').exists()];assert not active,active
summary=dict(phase='P7 paginated pending moderation and exact candidate inspection',checked_at=datetime.now(timezone.utc).isoformat(),
 base_commit=subprocess.check_output(['git','rev-parse','HEAD'],text=True).strip(),new_java_tests=11,
 changes=['Read-only review [page], 20 rows per page, all 512 pending records accessible in 26 pages; preserve submission-time/hash order.',
 'Read-only candidate <sha256> [page], complete 20-row pages including ACL/dependencies, every team/spawn/obstacle/objective and victory condition.',
 'Repeat candidate identity and recorded signing provenance; validate and label persisted approval/rejection without recovering publication.',
 'Console/player review permission before storage; literal text and escaped source controls, bounded completion and query links.',
 'Fail before partial output for unreadable/corrupt/symlink records; list validates the full bounded queue, exact inspection only its candidate and existing decision.'],
 compatibility='No design, queue, decision, signature or storage format change. Bare review now shows page 1 instead of the full queue. Source controls are escaped; content hashes identify exact stored JSON.',
 builds=builds,node_tests=50,python_auditor_tests=18,module_boundaries='passed',runtime=runtime,initial_attempts=attempts,
 development_verification='Initial targeted test omitted canonical sealing; corrected, 43 targeted tests passed. Two later hardening regressions brought full new tests to 11 / total860. Fixture first compile used package-private withMetadata; corrected with explicit constructor. Runtime failures retained: KeyObject argument, Mineflayer empty completion timeout, modified UTF-8 emoji decoding, and omitted reason during the harness rejection-signature self-check (before sending the rejection command). Final source packet decoder verifies exact original plain NBT bytes independently; production code did not change for harness corrections.',
 cleanup=dict(observed_pids=sorted(pids),all_observed_processes_exited=True),
 scope=['43 pending baselines and 64 dependency releases from Java fixtures; actual owner/editor player submissions and one trusted author-signed import on each server.',
 '45-record live pending list; 37 pages /735 fields for a semantically valid 32x32 map with512 obstacles,64 spawns,eight teams,16 objectives,64 editors and64 exact dependencies.',
 'Permissions,console parity,controls,static completion,bounds,legacy,unsigned/collaborative provenance,corrupt off-page records,POSIX denial,symlinks and repairs.',
 'Actual signed approve/reject and publication write fault, persisted approval inspection,normal restart without recovery,explicit signed recovery; queries preserve bytes and mtimes.',
 'Independent envelopes,design hashes,author/reviewer signatures,raw source NBT frames,complete rows and readonly snapshots; matching final documents and player checkpoints across servers.'],
 limitations=['512-entry queue and799-row/40-page representable format limits are unit-tested; runtime covers45 entries and735 rows/37 pages.',
 'Format maximum fixture deliberately exceeds semantic publication budgets; real large-map candidate independently passes topology/work checks.',
 'Offline clients/shared host do not establish human,physical power-loss,target-hardware performance or production identity/key custody acceptance.',
 'Stored author fingerprint records submission-time verification; query does not re-authorize through current trust pins. Each page reads current files, not a snapshot retained across commands.',
 'P9 atomic production provider is still unavailable,real settlement remains disabled and all phase gates are not complete.'],
 commands=dict(maven="JAVA_HOME=<jdk> PATH=<jdk>/bin:$PATH MAVEN_OPTS='-Xmx384m -XX:ActiveProcessorCount=2' sh mvnw -B -ntp '-DargLine=-Xmx192m -XX:ActiveProcessorCount=2' clean verify",
 signing='SGDESIGN_JAVA=<jdk>/bin/java SGDESIGN_VALIDATOR_JAR=<frozen-jar> node --test scripts/design_exchange_interop.test.mjs scripts/organization_signer.test.mjs',
 node='node --test scripts/server_benchmark.test.mjs scripts/protocol_proxy_smoke_helpers.test.mjs scripts/arena_review_sign.test.mjs scripts/design_exchange.test.mjs',
 python='python3 -m unittest discover -s scripts -p test_audit_*.py',independent='python3 docs/evidence/p7/candidates-20261127/review_candidates.py'))
summary['files']=[dict(path=str(p.relative_to(repo)),sha256=sha(p),bytes=p.stat().st_size) for p in sorted(dest.rglob('*')) if p.is_file() and '__pycache__' not in p.parts]
(repo/'docs/evidence/p7/candidates-20261127.json').write_text(json.dumps(summary,ensure_ascii=False,indent=2)+'\n')
print(json.dumps(dict(files=len(summary['files']),builds=builds,runtime=[dict(kind=r['kind'],checks=r['checks'],queries=r['queries'],review=r['independent_review']) for r in runtime]),indent=2))
