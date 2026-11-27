from pathlib import Path
from datetime import datetime,timezone
import hashlib,json,re,shutil,subprocess,zipfile
repo=Path.cwd();work=repo/'.work/arena-catalog-20261127';dest=repo/'docs/evidence/p7/catalog-20261127';dest.mkdir(parents=True,exist_ok=True)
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
for old,new in [('review_catalog.py','review_catalog.py'),('run_runtime.py','runtime-launcher.py'),('archive.py','archive.py')]:copy(work/old,new)
builds={};pids=set();attempts=[];runtime=[]
for j in [21,25]:
 log=(work/f'java{j}-verify.log').read_text();assert 'BUILD SUCCESS' in log
 counts=dict(zip(['tests','failures','errors','skipped'],map(sum,zip(*[tuple(map(int,m)) for m in re.findall(r'Tests run: (\d+), Failures: (\d+), Errors: (\d+), Skipped: (\d+).* -- in ',log)]))))
 assert counts==dict(tests=831,failures=0,errors=0,skipped=0)
 signing=(work/f'java{j}-signing.log').read_text();assert '# tests 85' in signing and '# pass 85' in signing and '# fail 0' in signing
 pids.update(map(int,re.findall(r'"(?:pid|processPid|failedPid)"\s*:\s*(\d+)',signing)))
 with zipfile.ZipFile(work/f'java{j}.jar') as new,zipfile.ZipFile(repo/f'.work/arena-collaboration-20261127/java{j}.jar') as old:
  ns=set(new.namelist());os=set(old.namelist());changed=[n for n in sorted(ns|os) if n not in ns or n not in os or new.read(n)!=old.read(n)]
 assert all(n.startswith('dev/stargenesis/paper/') and n.endswith('.class') for n in changed)
 builds[str(j)]=dict(counts=counts,plugin_sha256=sha(work/f'java{j}.jar'),signing_and_interoperability=85,changed_jar_entries=changed)
assert sha(repo/'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar')==builds['21']['plugin_sha256']
assert '# pass 50' in (work/'node.log').read_text() and '# fail 0' in (work/'node.log').read_text()
assert re.search(r'Ran 18 tests.*\n\nOK',(work/'python.log').read_text(),re.S)
assert (work/'boundaries.log').read_text().startswith('PASS:')
for kind in ['paper','folia']:
 workers=sorted(work.glob(f'{kind}-*-worker.json'));chosen=None
 for path in workers:
  worker=json.loads(path.read_text());name=path.name.removesuffix('-worker.json');result=json.loads((work/f'{name}.json').read_text())
  pids.add(worker['worker_pid']);pids.add(result['fixture_process']['pid'])
  assert result['lifecycle']=='completed' and not result.get('cleanup_error')
  for life in result['lifecycles']:pids.add(life['pid']);assert life['exit_code']==0
  attempts.append(dict(name=name,passed=result['passed'],checks=len(result['checks']),exit_code=worker['exit_code'],error=result.get('error'),plugin_sha256=result['plugin_sha256']))
  if result['passed'] and result['plugin_sha256']==builds['21']['plugin_sha256']:chosen=(name,result,worker)
 assert chosen is not None,kind
 for path in workers:
  name=path.name.removesuffix('-worker.json');run=work/name;prefix=kind if name==chosen[0] else 'attempts/'+name
  result=json.loads((work/f'{name}.json').read_text())
  for suffix,filename in [('.json','result.json'),('-worker.json','worker.json'),('-worker.log','worker.log'),('-script.mjs','runtime-script.mjs')]:copy(work/f'{name}{suffix}',prefix+'/'+filename)
  for filename in ['server.log','commands.log','ops.json']:copy(run/filename,prefix+'/'+filename)
  copy(run/'plugins/StarGenesis/config.yml',prefix+'/config.yml')
  if name==chosen[0]:
   for p in (run/'plugins/StarGenesis/player-state').rglob('*.state'):copy(p,prefix+'/final-player-state/'+str(p.relative_to(run/'plugins/StarGenesis/player-state')))
  folders=['checkpoints','fixtures','baseline-published','final-published'] if name==chosen[0] else ['checkpoints','fixtures']
  for folder in folders:
   for p in (run/folder).rglob('*'):
    if p.is_file():copy(p,prefix+'/'+str(p.relative_to(run)))
  assert sha(work/f'{name}-script.mjs')==result['script_sha256']
  assert sha(run/'server.log')==result['server_log_sha256'] and sha(run/'commands.log')==result['command_log_sha256']
 runtime.append(dict(kind=kind,attempt=chosen[0],checks=len(chosen[1]['checks']),passed=True,command=chosen[2]['command']))
subprocess.run(['python3',str(dest/'review_catalog.py')],check=True)
for record in runtime:record['independent_review']=json.loads((dest/record['kind']/'independent-review.json').read_text())
active=[pid for pid in sorted(pids) if Path(f'/proc/{pid}').exists()];assert not active,active
summary=dict(phase='P7 published arena catalog pagination and current ACL visibility',checked_at=datetime.now(timezone.utc).isoformat(),
 base_commit=subprocess.check_output(['git','rev-parse','HEAD'],text=True).strip(),new_java_tests=10,targeted_tests=15,
 changes=['Browse all visible published arena versions, 20 per page and at most 500 pages; IDs ascend and numeric semantic versions descend.',
 'Derive private history visibility and latest edit eligibility from the current published author/editor ACL, while public historical versions remain discoverable.',
 'Read and validate the entire bounded catalog before output; fail on storage faults or conflicting version/author history without partial results.',
 'Offer exact play/edit command suggestions, full-hash hover and read-only page navigation; queries do not write player or release records.'],
 compatibility='No design or checkpoint format changes. Catalog filtering removes private metadata from unauthorized listings. Every page command reads current storage; publications can move rows between separate commands.',
 builds=builds,node_tests=50,python_auditor_tests=18,module_boundaries='passed',runtime=runtime,attempts=attempts,
 development_verification='Ten new regressions and five existing store tests passed. An initial test-compilation package-access mistake was fixed before full builds. Both first runtime attempts exposed a JavaScript localeCompare expectation mismatch for punctuation; the harness now matches fixed character ordering. Final attempts used unchanged production JARs and passed.',
 cleanup=dict(observed_pids=sorted(pids),all_observed_processes_exited=True),
 scope=['Shared Linux host, three non-operator offline players and one offline operator reviewer per server.',
 '55 initial catalog releases are direct Java fixtures, not evidence of their review path. Each runtime performs four actual signed publications, with grant, public history, revocation and regrant.',
 'Later-page play/edit, canonical page parsing, static completion, per-actor counts/bounds, unreadable hidden files and root, directory symlinks, repair and normal restart.',
 'Independent Python recalculates every page from archived per-query catalogs, validates hashes and action commands, and verifies checkpoint and signed-decision envelopes.'],
 limitations=['No human usability, production identity/key custody, physical power-loss, cluster takeover or target-hardware performance acceptance.',
 'The 10,000-release / 500-page bound is exercised in unit tests, not a 10,000-release runtime or performance acceptance.',
 'P9 still lacks a published atomic two-nation/domain-bound provider. Real settlement remains disabled and P1–P11 are not all accepted.'],
 commands=dict(fixture_compile='javac -cp <frozen-java21.jar> -d <fixture-classes> scripts/fixtures/ArenaCatalogFixtures.java',maven="JAVA_HOME=<jdk> PATH=<jdk>/bin:$PATH MAVEN_OPTS='-Xmx384m -XX:ActiveProcessorCount=2' sh mvnw -B -ntp '-DargLine=-Xmx192m -XX:ActiveProcessorCount=2' clean verify",
 signing='SGDESIGN_JAVA=<jdk>/bin/java SGDESIGN_VALIDATOR_JAR=<frozen-jar> node --test scripts/design_exchange_interop.test.mjs scripts/organization_signer.test.mjs',
 node='node --test scripts/server_benchmark.test.mjs scripts/protocol_proxy_smoke_helpers.test.mjs scripts/arena_review_sign.test.mjs scripts/design_exchange.test.mjs',
 python="python3 -m unittest discover -s scripts -p 'test_audit_*.py'",boundaries='python3 scripts/check_boundaries.py',
 independent_review='python3 docs/evidence/p7/catalog-20261127/review_catalog.py'))
summary['files']={str(p.relative_to(dest)):sha(p) for p in sorted(dest.rglob('*')) if p.is_file() and '__pycache__' not in p.parts}
dest.with_suffix('.json').write_text(json.dumps(summary,indent=2,ensure_ascii=False)+'\n')
print(json.dumps(dict(files=len(summary['files']),runtime_checks=sum(r['checks'] for r in runtime),all_observed_processes_exited=True)))
