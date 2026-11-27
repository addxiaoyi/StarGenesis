from pathlib import Path
from datetime import datetime,timezone
import hashlib,json,re,shutil,subprocess,sys,zipfile
repo=Path.cwd();work=repo/'.work/arena-export-20261127';dest=repo/'docs/evidence/p7/export-20261127';dest.mkdir(parents=True,exist_ok=True)
partial='--partial' in sys.argv
def sha(p):return hashlib.sha256(p.read_bytes()).hexdigest()
def copy(p,name):
 target=dest/name;target.parent.mkdir(parents=True,exist_ok=True);shutil.copy2(p,target)
sources=subprocess.check_output(['git','diff','HEAD','--name-only'],text=True).splitlines()+subprocess.check_output(['git','ls-files','--others','--exclude-standard'],text=True).splitlines()+[
 'scripts/server_benchmark.mjs','scripts/protocol_proxy_smoke_helpers.mjs','scripts/arena_review_sign.mjs','scripts/design_exchange.mjs','scripts/check_boundaries.py',
 'stargenesis-design/src/main/java/dev/stargenesis/design/ArenaRulesetEditorSession.java',
 'stargenesis-design/src/main/java/dev/stargenesis/design/ArenaRuleset.java',
 'stargenesis-design/src/main/java/dev/stargenesis/design/ArenaRulesetValidator.java',
 'stargenesis-design/src/main/java/dev/stargenesis/design/DesignCodec.java',
 'stargenesis-design/src/main/resources/examples/arena_ruleset-v2.json',
 'stargenesis-design/src/main/resources/examples/arena_ruleset.json',
 'stargenesis-paper/src/main/java/dev/stargenesis/paper/PlayerStateStore.java',
 'stargenesis-paper/src/main/java/dev/stargenesis/paper/PlayerStateFileStore.java',
 'stargenesis-paper/src/main/java/dev/stargenesis/paper/BoundedFileReader.java',
 'stargenesis-paper/src/main/java/dev/stargenesis/paper/ArenaReviewQueue.java',
 'stargenesis-paper/src/main/java/dev/stargenesis/paper/PublishedDesignStore.java']
for name in sorted(set(sources)):
 if not name.startswith('docs/evidence/') and (repo/name).is_file():copy(repo/name,'source/'+name)
for old,new in [('review_export.py','review_export.py'),('run_runtime.py','runtime-launcher.py'),('run_checks.py','checks-launcher.py'),('archive.py','archive.py')]:copy(work/old,new)
runtime=[];pids=set();attempts=[]
for kind in ['paper','folia']:
 name=f'{kind}-01';workerPath=work/f'{name}-worker.json'
 if not workerPath.exists():continue
 worker=json.loads(workerPath.read_text())
 if 'exit_code' not in worker:assert partial;continue
 run=work/name;result=json.loads((work/f'{name}.json').read_text());prefix='attempts/'+name
 assert result['lifecycle']=='completed' and not result.get('cleanup_error')
 pids.add(worker['worker_pid'])
 for life in result['lifecycles']:pids.add(life['pid']);assert life['exit_code']==0 or life['signal']=='SIGKILL'
 for suffix,filename in [('.json','result.json'),('-worker.json','worker.json'),('-worker.log','worker.log'),('-script.mjs','runtime-script.mjs')]:copy(work/f'{name}{suffix}',prefix+'/'+filename)
 for filename in ['server.log','commands.log','ops.json']:copy(run/filename,prefix+'/'+filename)
 for folder in ['checkpoints','fixtures','exports']:
  for f in (run/folder).rglob('*'):
   if f.is_file():copy(f,prefix+'/'+str(f.relative_to(run)))
 doc=json.loads((run/'exports/private.json').read_text())
 assert len(doc['layout']['teams'])==2 and doc['layout']['teams'][0]['spawns'][0]==dict(x=0,y=0)
 findings=dict(runtime_checks_passed=result['passed'],checks=len(result['checks']),intended_three_team_map_coverage=False,
  finding='Initial harness edited the map but omitted preview/save before grant. The existing grant command starts from the saved rule, so the actual exported and signed documents contain the original two-team map. Independent review detected the missing custom-map coverage. Final harness explicitly saves and asserts the three-team rule before granting; production export code and JAR are unchanged.',
  follow_up='Arena grant/revoke currently replace unsaved edits with the saved baseline; address this separately to preserve pending drafts.',plugin_sha256=result['plugin_sha256'])
 (dest/prefix/'independent-review-findings.json').write_text(json.dumps(findings,indent=2)+'\n')
 attempts.append(dict(name=name,exit_code=worker['exit_code'],**findings))
for kind in ['paper','folia']:
 path=work/f'{kind}-02-worker.json'
 if not path.exists():assert partial;continue
 worker=json.loads(path.read_text());name=f'{kind}-02'
 if 'exit_code' not in worker:assert partial;continue
 result=json.loads((work/f'{name}.json').read_text());pids.add(worker['worker_pid'])
 assert result['passed'] and result['lifecycle']=='completed' and not result.get('cleanup_error')
 for life in result['lifecycles']:pids.add(life['pid']);assert life['exit_code']==0 or life['signal']=='SIGKILL'
 run=work/name
 if (dest/kind).exists():shutil.rmtree(dest/kind)
 for suffix,filename in [('.json','result.json'),('-worker.json','worker.json'),('-worker.log','worker.log'),('-script.mjs','runtime-script.mjs')]:copy(work/f'{name}{suffix}',kind+'/'+filename)
 for filename in ['server.log','commands.log','ops.json']:copy(run/filename,kind+'/'+filename)
 copy(run/'plugins/StarGenesis/config.yml',kind+'/config.yml')
 for folder in ['checkpoints','fixtures','exports']:
  for p in (run/folder).rglob('*'):
   if p.is_file():copy(p,kind+'/'+str(p.relative_to(run)))
 for folder in ['design-exports','published-designs']:
  for p in (run/'plugins/StarGenesis'/folder).rglob('*'):
   if p.is_file():copy(p,kind+'/'+str(p.relative_to(run/'plugins/StarGenesis')))
 assert sha(work/f'{name}-script.mjs')==result['script_sha256']
 assert sha(run/'server.log')==result['server_log_sha256'] and sha(run/'commands.log')==result['command_log_sha256']
 runtime.append(dict(kind=kind,attempt=name,checks=len(result['checks']),passed=True,command=worker['command']))
subprocess.run(['python3',str(dest/'review_export.py'),*[r['kind'] for r in runtime]],check=True)
if partial:raise SystemExit('Partial archive independently verified')
assert len(runtime)==2
for path in work.glob('*.log'):
 if '-worker.' not in path.name:copy(path,path.name)
copy(work/'checks-processes.json','checks-processes.json')
for process in json.loads((work/'checks-processes.json').read_text()):pids.add(process['pid']);assert process['exit_code']==0
builds={}
for j in [21,25]:
 log=(work/f'java{j}-verify.log').read_text();assert 'BUILD SUCCESS' in log
 counts=dict(zip(['tests','failures','errors','skipped'],map(sum,zip(*[tuple(map(int,m)) for m in re.findall(r'Tests run: (\d+), Failures: (\d+), Errors: (\d+), Skipped: (\d+).* -- in ',log)]))))
 assert counts==dict(tests=849,failures=0,errors=0,skipped=0),counts
 signing=(work/f'java{j}-signing.log').read_text();assert '# tests 85' in signing and '# pass 85' in signing and '# fail 0' in signing
 pids.update(map(int,re.findall(r'"(?:pid|processPid|failedPid)"\s*:\s*(\d+)',signing)))
 with zipfile.ZipFile(work/f'java{j}.jar') as new,zipfile.ZipFile(repo/f'.work/arena-clone-20261127/java{j}-final.jar') as old:
  ns=set(new.namelist());os=set(old.namelist());changed=[n for n in sorted(ns|os) if n not in ns or n not in os or new.read(n)!=old.read(n)]
 assert all(n.startswith('dev/stargenesis/paper/') and n.endswith('.class') for n in changed)
 builds[str(j)]=dict(counts=counts,plugin_sha256=sha(work/f'java{j}.jar'),signing_and_interoperability=85,changed_jar_entries=changed)
assert sha(repo/'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar')==builds['21']['plugin_sha256']
assert '# pass 50' in (work/'node.log').read_text() and '# fail 0' in (work/'node.log').read_text()
assert re.search(r'Ran 18 tests.*\n\nOK',(work/'python.log').read_text(),re.S)
assert (work/'boundaries.log').read_text().startswith('PASS:')
for record in runtime:
 record['independent_review']=json.loads((dest/record['kind']/'independent-review.json').read_text())
 assert json.loads((dest/record['kind']/'result.json').read_text())['plugin_sha256']==builds['21']['plugin_sha256']
active=[pid for pid in sorted(pids) if Path(f'/proc/{pid}').exists()];assert not active,active
summary=dict(phase='P7/P10 saved arena JSON export and offline author signing',checked_at=datetime.now(timezone.utc).isoformat(),
 base_commit=subprocess.check_output(['git','rev-parse','HEAD'],text=True).strip(),new_java_tests=6,targeted_tests=24,
 changes=['Export a player-authored saved arena ruleset with explicit identity/version/private-or-cloneable ACL using the existing confirmation and bounded canonical JSON store.',
 'Preserve schema 1/2, all parameters/map/victory rules and exact dependencies; clear editor grants and reject collaborative editors impersonating the author.',
 'Recheck exact saved bytes and player permission on confirmation, allow draft-only edits, and retry storage failures safely without changing player state.',
 'Support arena_ruleset export filenames within the existing shared 256 total/16 per author quotas, and expose player command/help/completion.',
 'Verify offline author signatures enter moderation, persist the verified author fingerprint, and require a separate signed reviewer decision before exact immutable publication and reuse.'],
 compatibility='No design, player-state, signature or moderation format change. Arena export never publishes/reserves a version, upgrades legacy schema or inherits editor grants. Private keys remain outside the server process.',
 builds=builds,preliminary_attempts=attempts,node_tests=50,python_auditor_tests=18,module_boundaries='passed',runtime=runtime,
 development_verification='All 24 targeted tests and final full builds/signing checks passed. First Paper/Folia runs passed 25 runtime checks but independent review detected missing custom-map coverage: the harness had omitted preview/save before the existing grant command. Both final runs use the corrected explicit-save fixture; the initial scripts, outputs, files and independent findings are retained. No production JAR changed during runtime correction.',
 cleanup=dict(observed_pids=sorted(pids),all_observed_processes_exited=True),
 scope=['Three non-operator offline players and one offline operator reviewer per server on a shared Linux host.',
 'Actual editor/collaboration/save/export/cancel commands, a real concurrent save, storage read/write faults, owned-JVM SIGKILL and restart reuse with unchanged file mtimes.',
 'Three exported and signed artifacts per server include private and public schema-2 rules and a legacy rule; each waits for signed review. Two additional local signed publications cover source and peer copy.',
 'Public exports are copied into a peer private draft with exact provenance and separately reviewed, and other players create/join a room from the published export.',
 'Independent Python decodes checkpoints, rehashes documents, verifies author/reviewer signatures and decision fingerprints, and compares both servers\' corresponding records/exports/releases.'],
 limitations=['No human usability, production identity/key custody, physical power-loss, cluster takeover or target-hardware performance acceptance.',
 'Administrators retrieve JSON files manually; export does not provide downloading, reserve a version or bypass dependency/review constraints.',
 'P9 still lacks a published atomic two-nation/domain-bound provider. Real settlement remains disabled and P1-P11 are not all accepted.'],
 commands=dict(maven="JAVA_HOME=<jdk> PATH=<jdk>/bin:$PATH MAVEN_OPTS='-Xmx384m -XX:ActiveProcessorCount=2' sh mvnw -B -ntp '-DargLine=-Xmx192m -XX:ActiveProcessorCount=2' clean verify",
 signing='SGDESIGN_JAVA=<jdk>/bin/java SGDESIGN_VALIDATOR_JAR=<frozen-jar> node --test scripts/design_exchange_interop.test.mjs scripts/organization_signer.test.mjs',
 node='node --test scripts/server_benchmark.test.mjs scripts/protocol_proxy_smoke_helpers.test.mjs scripts/arena_review_sign.test.mjs scripts/design_exchange.test.mjs',
 python='python3 -m unittest discover -s scripts -p test_audit_*.py',independent='python3 docs/evidence/p7/export-20261127/review_export.py'))
summary['files']=[dict(path=str(p.relative_to(repo)),sha256=sha(p),bytes=p.stat().st_size) for p in sorted(dest.rglob('*')) if p.is_file() and '__pycache__' not in p.parts]
(repo/'docs/evidence/p7/export-20261127.json').write_text(json.dumps(summary,ensure_ascii=False,indent=2)+'\n')
print(json.dumps(dict(files=len(summary['files']),builds=builds,runtime=[dict(kind=r['kind'],checks=r['checks'],review=r['independent_review']) for r in runtime]),indent=2))
