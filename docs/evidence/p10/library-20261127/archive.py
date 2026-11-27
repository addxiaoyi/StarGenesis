from pathlib import Path
from datetime import datetime, timezone
import hashlib, json, re, shutil, subprocess, zipfile
repo = Path.cwd(); work = repo/'.work/design-library-20261127'; dest = repo/'docs/evidence/p10/library-20261127'
dest.mkdir(parents=True, exist_ok=True)
def sha(p): return hashlib.sha256(p.read_bytes()).hexdigest()
def copy(p, name):
    target=dest/name;target.parent.mkdir(parents=True,exist_ok=True);shutil.copy2(p,target)
sources=subprocess.check_output(['git','diff','HEAD','--name-only'],text=True).splitlines()+subprocess.check_output(['git','ls-files','--others','--exclude-standard'],text=True).splitlines()+[
    'scripts/server_benchmark.mjs','scripts/protocol_proxy_smoke_helpers.mjs','scripts/check_boundaries.py',
    *[f'stargenesis-paper/src/main/java/dev/stargenesis/paper/{n}.java' for n in ['SignedDesignArchiveStore','DesignSigningTrustFileStore','DesignCloneService','DesignCloneMenu','PlayerStateStore','PlayerStateFileStore']],
    *[f'stargenesis-design/src/main/java/dev/stargenesis/design/{n}.java' for n in ['DesignExchange','SignedDesignArtifact','DesignCodec']]]
for name in sorted(set(sources)):
    if not name.startswith('docs/evidence/') and (repo/name).is_file(): copy(repo/name,'source/'+name)
for name in ['run_runtime.py','run_checks.py','review_library.py','review_library-initial.py','review_clones.py','review_grid.py','archive.py','checks-processes.json']: copy(work/name,name)
for path in work.glob('*.log'):
    if '-worker.' not in path.name: copy(path,path.name)
assert 'Tests run: 10, Failures: 0, Errors: 0, Skipped: 0' in (work/'targeted.log').read_text()
pids=set();builds={}
for process in json.loads((work/'checks-processes.json').read_text()):pids.add(process['pid']);assert process['exit_code']==0
for j in [21,25]:
    log=(work/f'java{j}-verify.log').read_text();assert 'BUILD SUCCESS' in log
    counts=dict(zip(['tests','failures','errors','skipped'],map(sum,zip(*[tuple(map(int,m)) for m in re.findall(r'Tests run: (\d+), Failures: (\d+), Errors: (\d+), Skipped: (\d+).* -- in ',log)]))))
    assert counts==dict(tests=870,failures=0,errors=0,skipped=0),counts
    signing=(work/f'java{j}-signing.log').read_text();assert '# tests 85' in signing and '# pass 85' in signing and '# fail 0' in signing
    pids.update(map(int,re.findall(r'"(?:pid|processPid|failedPid)"\s*:\s*(\d+)',signing)))
    with zipfile.ZipFile(work/f'java{j}.jar') as current,zipfile.ZipFile(repo/f'.work/protocol-chip-menu-20261127/java{j}.jar') as old:
        a,b=set(current.namelist()),set(old.namelist());changed=[n for n in sorted(a|b) if n not in a or n not in b or current.read(n)!=old.read(n)]
    assert all(n.startswith(('dev/stargenesis/paper/DesignLibrary','dev/stargenesis/paper/StarGenesisPlugin')) and n.endswith('.class') for n in changed)
    builds[str(j)]=dict(counts=counts,plugin_sha256=sha(work/f'java{j}.jar'),signing_and_interoperability=85,changed_jar_entries=changed)
assert sha(repo/'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar')==builds['21']['plugin_sha256']
assert '# pass 50' in (work/'node.log').read_text() and '# fail 0' in (work/'node.log').read_text()
assert re.search(r'Ran 18 tests.*\n\nOK',(work/'python.log').read_text(),re.S)
assert (work/'boundaries.log').read_text().startswith('PASS:')
runtimes=[];attempts=[]
for worker_path in sorted(work.glob('*-worker.json')):
    name=worker_path.name.removesuffix('-worker.json');directory=work/name
    worker=json.loads(worker_path.read_text());result=json.loads((work/f'{name}.json').read_text());passed=result['passed']
    prefix=result['kind'] if passed else 'attempts/'+name
    pids.add(worker['worker_pid']);assert result['lifecycle']=='completed' and not result.get('cleanup_error')
    assert worker['exit_code']==(0 if passed else 1)
    for life in result['lifecycles']:pids.add(life['pid']);assert life['exit_code']==0
    fixture=result['fixture_process'];pids.add(fixture['pid']);assert fixture['exit_code']==0
    for suffix,filename in [('.json','result.json'),('-worker.json','worker.json'),('-worker.log','worker.log'),('-script.mjs','runtime-script.mjs')]:copy(work/f'{name}{suffix}',prefix+'/'+filename)
    for filename in ['server.log','commands.log','fixtures.log','ops.json']:copy(directory/filename,prefix+'/'+filename)
    copy(directory/'plugins/StarGenesis/config.yml',prefix+'/config.yml')
    assert sha(work/f'{name}-script.mjs')==result['script_sha256']
    assert sha(directory/'server.log')==result['server_log_sha256'] and sha(directory/'commands.log')==result['command_log_sha256']
    assert result['plugin_sha256']==builds['21']['plugin_sha256']
    if passed:
        for folder in ['fixtures','checkpoints']:
            for p in (directory/folder).glob('*'):
                if p.is_file():copy(p,prefix+'/'+folder+'/'+p.name)
        runtimes.append(dict(kind=result['kind'],attempt=name,checks=len(result['checks']),queries=len(result['queries']),passed=True,command=worker['command']))
    else:
        assert result['checks'].get('static_completion_exposes_command_and_bounded_pages_without_artifact_lookup') is False
        attempts.append(dict(attempt=name,error=result['error'],reason='Harness expected five suggestions for prefix 1; Minecraft omits the exact matching 1 and correctly returns 10..13. Final script requests all thirteen page suggestions. Production code unchanged.'))
assert len(runtimes)==2 and {r['kind'] for r in runtimes}=={'paper','folia'}
subprocess.run(['python3',str(dest/'review_library.py')],check=True)
for run in runtimes:run['independent_review']=json.loads((dest/run['kind']/'independent-review.json').read_text())
active=[pid for pid in sorted(pids) if Path(f'/proc/{pid}').exists()];assert not active,active
summary=dict(phase='P2/P3/P10 player signed design library',checked_at=datetime.now(timezone.utc).isoformat(),base_commit=subprocess.check_output(['git','rev-parse','HEAD'],text=True).strip(),
    new_java_tests=10,targeted_tests=10,builds=builds,node_tests=50,python_auditor_tests=18,module_boundaries='passed',runtime=runtimes,attempts=attempts,
    independent_review_correction='Initial auditor incorrectly disallowed every click event on legacy admin permission errors. The server auto-links the permission name as an open_url. Final auditor allows exactly that observed URL on that exact denied-admin query; all library errors still require no clicks and every successful row/navigation command is verified. Initial reviewer retained; no production or runtime change.',
    changes=['Add blueprint/program library [page] under the existing editor permission, showing 20 entries per page and at most 13 pages for 256 artifacts.',
             'Filter by exact artifact kind/read ACL and current author key before pagination. Read-only artifacts remain visible without clone suggestions; revoked or rotated signatures disappear.',
             'Sort by ID, descending numeric version, author UUID and artifact hash; preserve distinct signed artifacts sharing ID/version.',
             'Validate the whole archive before output. Relevant pin/read/corruption/link failures reject the query without partial rows. No player state writes or open-menu changes.',
             'Offer precise clone suggestions and read-only pagination. Existing confirmation rechecks current trust, permissions and editable budgets.'],
    compatibility='No archive, player checkpoint, signature or permission format change. Historical admin inspection remains available. No new publication or automatic execution path.',
    cleanup=dict(observed_pids=sorted(pids),all_observed_processes_exited=True),
    scope=['104 separately signed fixtures per server are actually imported via the production console. Three non-operator players query public/private/read-only entries, pages, revoked/rotated pins and same-ID/version distinct authors.',
           'POSIX archive/pin read denial, hidden other-kind corrupt record and record/directory links, repairs, command/page completion and admin permission rejection.',
           'Pending program clone fails after revocation, retries after restoring the pin, saves a private provenance-bound copy and runs. Authorized private blueprint is copied, saved and assembled. Normal restart preserves exact player records and library results.',
           'Independent Ed25519 verification of all final fixture artifacts, content hashes, query ACL/trust/order/counts/clicks, read-only snapshots, editor provenance, laboratory replay and assembly state.'],
    limitations=['Full 256-artifact/13-page capacity is a unit test; each real server has 104 artifacts including unsupported library kinds. Readable designs can still fail clone budget checks.',
                 'Each page is a fresh read; imports/trust changes can alter pagination. The archive does not assign globally unique identity/version ownership.',
                 'Shared-host offline clients and temporary signing fixtures do not constitute human, production identity/key custody, physical power-loss or target-hardware performance acceptance.',
                 'P9 published atomic production provider remains unavailable; real settlement stays disabled and all-phase completion remains unproven.'],
    commands=dict(maven="JAVA_HOME=<jdk> PATH=<jdk>/bin:$PATH MAVEN_OPTS='-Xmx384m -XX:ActiveProcessorCount=2' sh mvnw -B -ntp '-DargLine=-Xmx192m -XX:ActiveProcessorCount=2' clean verify",
                  signing='SGDESIGN_JAVA=<jdk>/bin/java SGDESIGN_VALIDATOR_JAR=<frozen-jar> node --test scripts/design_exchange_interop.test.mjs scripts/organization_signer.test.mjs',
                  node='node --test scripts/server_benchmark.test.mjs scripts/protocol_proxy_smoke_helpers.test.mjs scripts/arena_review_sign.test.mjs scripts/design_exchange.test.mjs',
                  independent='python3 docs/evidence/p10/library-20261127/review_library.py'))
summary['files']=[dict(path=str(p.relative_to(repo)),sha256=sha(p),bytes=p.stat().st_size) for p in sorted(dest.rglob('*')) if p.is_file() and '__pycache__' not in p.parts]
(repo/'docs/evidence/p10/library-20261127.json').write_text(json.dumps(summary,ensure_ascii=False,indent=2)+'\n')
print(json.dumps(dict(files=len(summary['files']),runtime=[{k:r[k] for k in ['kind','checks','queries','independent_review']} for r in runtimes],attempts=len(attempts)),indent=2))
