from pathlib import Path
from datetime import datetime,timezone
import hashlib,json,re,shutil,subprocess,zipfile
repo=Path.cwd();work=repo/'.work/arena-grants-20261127';dest=repo/'docs/evidence/p7/draft-grants-20261127';dest.mkdir(parents=True,exist_ok=True)
def sha(p):return hashlib.sha256(p.read_bytes()).hexdigest()
def copy(p,name):
 target=dest/name;target.parent.mkdir(parents=True,exist_ok=True);shutil.copy2(p,target)
sources=subprocess.check_output(['git','diff','HEAD','--name-only'],text=True).splitlines()+subprocess.check_output(['git','ls-files','--others','--exclude-standard'],text=True).splitlines()+[
 'scripts/server_benchmark.mjs','scripts/protocol_proxy_smoke_helpers.mjs','scripts/arena_review_sign.mjs','scripts/check_boundaries.py',
 'stargenesis-design/src/main/java/dev/stargenesis/design/ArenaRulesetEditorSession.java','stargenesis-design/src/main/java/dev/stargenesis/design/ArenaRuleset.java',
 'stargenesis-design/src/main/java/dev/stargenesis/design/ArenaRulesetValidator.java','stargenesis-design/src/main/java/dev/stargenesis/design/DesignCodec.java',
 'stargenesis-design/src/main/resources/examples/arena_ruleset-v2.json','stargenesis-design/src/main/resources/examples/arena_ruleset.json',
 'stargenesis-paper/src/main/java/dev/stargenesis/paper/PlayerStateStore.java','stargenesis-paper/src/main/java/dev/stargenesis/paper/PlayerStateFileStore.java',
 'stargenesis-paper/src/main/java/dev/stargenesis/paper/ArenaReviewQueue.java','stargenesis-paper/src/main/java/dev/stargenesis/paper/PublishedDesignStore.java']
for name in sorted(set(sources)):
 if not name.startswith('docs/evidence/') and (repo/name).is_file():copy(repo/name,'source/'+name)
for old,new in [('review_grants.py','review_grants.py'),('run_runtime.py','runtime-launcher.py'),('run_checks.py','checks-launcher.py'),('archive.py','archive.py')]:copy(work/old,new)
for path in work.glob('*.log'):
 if '-worker.' not in path.name:copy(path,path.name)
copy(work/'checks-processes.json','checks-processes.json')
pids=set();builds={}
for process in json.loads((work/'checks-processes.json').read_text()):pids.add(process['pid']);assert process['exit_code']==0
for j in [21,25]:
 log=(work/f'java{j}-verify.log').read_text();assert 'BUILD SUCCESS' in log
 counts=dict(zip(['tests','failures','errors','skipped'],map(sum,zip(*[tuple(map(int,m)) for m in re.findall(r'Tests run: (\d+), Failures: (\d+), Errors: (\d+), Skipped: (\d+).* -- in ',log)]))))
 assert counts==dict(tests=849,failures=0,errors=0,skipped=0),counts
 signing=(work/f'java{j}-signing.log').read_text();assert '# tests 85' in signing and '# pass 85' in signing and '# fail 0' in signing
 pids.update(map(int,re.findall(r'"(?:pid|processPid|failedPid)"\s*:\s*(\d+)',signing)))
 with zipfile.ZipFile(work/f'java{j}.jar') as new,zipfile.ZipFile(repo/f'.work/arena-export-20261127/java{j}.jar') as old:
  ns=set(new.namelist());os=set(old.namelist());changed=[n for n in sorted(ns|os) if n not in ns or n not in os or new.read(n)!=old.read(n)]
 assert all(n.startswith('dev/stargenesis/paper/ArenaRulesetMenu') and n.endswith('.class') for n in changed)
 builds[str(j)]=dict(counts=counts,plugin_sha256=sha(work/f'java{j}.jar'),signing_and_interoperability=85,changed_jar_entries=changed)
assert sha(repo/'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar')==builds['21']['plugin_sha256']
assert '# pass 50' in (work/'node.log').read_text() and '# fail 0' in (work/'node.log').read_text()
assert re.search(r'Ran 18 tests.*\n\nOK',(work/'python.log').read_text(),re.S)
assert (work/'boundaries.log').read_text().startswith('PASS:')
runtime=[]
for kind,attempt,prefix in [('paper','before','before'),('paper','01','paper'),('folia','01','folia')]:
 name=f'{kind}-{attempt}';run=work/name;worker=json.loads((work/f'{name}-worker.json').read_text());result=json.loads((work/f'{name}.json').read_text())
 pids.add(worker['worker_pid']);assert result['lifecycle']=='completed' and not result.get('cleanup_error')
 assert worker['exit_code']==(1 if attempt=='before' else 0)
 for life in result['lifecycles']:pids.add(life['pid']);assert life['exit_code']==0 or life['signal']=='SIGKILL'
 for suffix,filename in [('.json','result.json'),('-worker.json','worker.json'),('-worker.log','worker.log'),('-script.mjs','runtime-script.mjs')]:copy(work/f'{name}{suffix}',prefix+'/'+filename)
 for filename in ['server.log','commands.log','ops.json']:copy(run/filename,prefix+'/'+filename)
 copy(run/'plugins/StarGenesis/config.yml',prefix+'/config.yml')
 for folder in ['checkpoints','fixtures']:
  for p in (run/folder).rglob('*'):
   if p.is_file():copy(p,prefix+'/'+str(p.relative_to(run)))
 for folder in ['player-state','published-designs']:
  for p in (run/'plugins/StarGenesis'/folder).rglob('*'):
   if p.is_file():copy(p,prefix+'/'+str(p.relative_to(run/'plugins/StarGenesis')))
 assert sha(work/f'{name}-script.mjs')==result['script_sha256']
 assert sha(run/'server.log')==result['server_log_sha256'] and sha(run/'commands.log')==result['command_log_sha256']
 if attempt=='before':assert not result['passed'] and result['plugin_sha256']==sha(repo/'.work/arena-export-20261127/java21.jar')
 else:
  assert result['passed'] and result['plugin_sha256']==builds['21']['plugin_sha256']
  runtime.append(dict(kind=kind,attempt=name,checks=len(result['checks']),passed=True,command=worker['command']))
subprocess.run(['python3',str(dest/'review_grants.py')],check=True)
for record in runtime:record['independent_review']=json.loads((dest/record['kind']/'independent-review.json').read_text())
active=[pid for pid in sorted(pids) if Path(f'/proc/{pid}').exists()];assert not active,active
summary=dict(phase='P7 preserve active arena drafts during author grant/revoke',checked_at=datetime.now(timezone.utc).isoformat(),
 base_commit=subprocess.check_output(['git','rev-parse','HEAD'],text=True).strip(),new_java_tests=0,
 changes=['Resume the current arena editor checkpoint for grant/revoke instead of rebuilding it from the outer saved design.',
 'Validate and save the entire current draft with the changed editor list and next patch version; preserve pending dimensions/map/sharing and exact selected-copy provenance.',
 'Check the current draft author and latest published ACL; a revoked foreign outer save no longer blocks a valid personal copy.',
 'Keep the existing first-save requirement, validation, atomic saved/checkpoint commit, failure rollback and successful-save clearing of preview/undo.'],
 compatibility='No command, permission, persistence, signature or budget format change. Grant/revoke already save immediately; that save now includes the active draft as documented. Invalid drafts no longer silently fall back to old valid content.',
 builds=builds,node_tests=50,python_auditor_tests=18,module_boundaries='passed',runtime=runtime,
 regression=json.loads((dest/'before/independent-review.json').read_text()),
 development_verification='The same real Paper script fails with the preceding frozen export JAR: width 17/spawn x=2/shared draft becomes the old width 16/spawn x=0/private save on grant. Both fixed server runs pass. Existing full suites and signing checks pass on each JDK; no Java unit test was added for this menu wiring change.',
 cleanup=dict(observed_pids=sorted(pids),all_observed_processes_exited=True),
 scope=['Three non-operator offline players and one offline operator reviewer per server; seven actual signed publications in each fixed run.',
 'Pending map/dimensions/sharing/version, grant and revoke, collaborative-author rejection, latest revocation, new personal copy over revoked foreign saved data and legacy copy.',
 'Invalid map, saved/ACL read faults, write failures with unchanged held menu, duplicate grant/absent revoke, retry and owned-JVM SIGKILL recovery.',
 'Independent checkpoints, design hashes and decision signatures; exact corresponding player states and releases match between servers; old-JAR loss separately decoded.'],
 limitations=['Shared-host offline clients do not constitute human, physical power-loss, target-hardware performance or production identity/key-custody acceptance.',
 'A successful grant/revoke validates and saves all pending edits and clears undo as before; the permission only becomes authoritative after signed publication.',
 'P9 atomic production provider is still unavailable, real settlement remains disabled and all phase gates are not yet complete.'],
 commands=dict(maven="JAVA_HOME=<jdk> PATH=<jdk>/bin:$PATH MAVEN_OPTS='-Xmx384m -XX:ActiveProcessorCount=2' sh mvnw -B -ntp '-DargLine=-Xmx192m -XX:ActiveProcessorCount=2' clean verify",
 signing='SGDESIGN_JAVA=<jdk>/bin/java SGDESIGN_VALIDATOR_JAR=<frozen-jar> node --test scripts/design_exchange_interop.test.mjs scripts/organization_signer.test.mjs',
 node='node --test scripts/server_benchmark.test.mjs scripts/protocol_proxy_smoke_helpers.test.mjs scripts/arena_review_sign.test.mjs scripts/design_exchange.test.mjs',
 python='python3 -m unittest discover -s scripts -p test_audit_*.py',independent='python3 docs/evidence/p7/draft-grants-20261127/review_grants.py'))
summary['files']=[dict(path=str(p.relative_to(repo)),sha256=sha(p),bytes=p.stat().st_size) for p in sorted(dest.rglob('*')) if p.is_file() and '__pycache__' not in p.parts]
(repo/'docs/evidence/p7/draft-grants-20261127.json').write_text(json.dumps(summary,ensure_ascii=False,indent=2)+'\n')
print(json.dumps(dict(files=len(summary['files']),builds=builds,runtime=[dict(kind=r['kind'],checks=r['checks'],review=r['independent_review']) for r in runtime]),indent=2))
