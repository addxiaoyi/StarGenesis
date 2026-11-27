from pathlib import Path
from datetime import datetime, timezone
import hashlib, json, re, shutil, subprocess, zipfile

repo = Path.cwd(); work = repo/'.work/protocol-chip-menu-20261127'
dest = repo/'docs/evidence/p4/chip-menu-20261127'; dest.mkdir(parents=True, exist_ok=True)
def sha(path): return hashlib.sha256(path.read_bytes()).hexdigest()
def copy(path, name):
    target = dest/name; target.parent.mkdir(parents=True, exist_ok=True); shutil.copy2(path, target)
sources = subprocess.check_output(['git','diff','HEAD','--name-only'], text=True).splitlines() + subprocess.check_output(['git','ls-files','--others','--exclude-standard'], text=True).splitlines() + [
    'scripts/server_benchmark.mjs', 'scripts/protocol_proxy_smoke_helpers.mjs', 'scripts/check_boundaries.py',
    *[f'stargenesis-paper/src/main/java/dev/stargenesis/paper/{name}.java' for name in ['ProtocolChipState','ProtocolChipStateCodec','PlayerStateStore','PlayerStateFileStore','ProtocolNetworkService','ProtocolInboxCheckpointCodec','ProtocolInboxCheckpoint']]]
for name in sorted(set(sources)):
    if not name.startswith('docs/evidence/') and (repo/name).is_file(): copy(repo/name, 'source/'+name)
for name in ['run_runtime.py','run_checks.py','review_chips.py','archive.py','checks-processes.json']: copy(work/name, name)
for path in work.glob('*.log'):
    if '-worker.' not in path.name: copy(path, path.name)
pids = set(); builds = {}
for process in json.loads((work/'checks-processes.json').read_text()):
    pids.add(process['pid']); assert process['exit_code'] == 0
for j in [21,25]:
    log = (work/f'java{j}-verify.log').read_text(); assert 'BUILD SUCCESS' in log
    counts = dict(zip(['tests','failures','errors','skipped'],map(sum,zip(*[tuple(map(int,m)) for m in re.findall(r'Tests run: (\d+), Failures: (\d+), Errors: (\d+), Skipped: (\d+).* -- in ',log)]))))
    assert counts == dict(tests=860,failures=0,errors=0,skipped=0), counts
    signing = (work/f'java{j}-signing.log').read_text(); assert '# tests 85' in signing and '# pass 85' in signing and '# fail 0' in signing
    pids.update(map(int,re.findall(r'"(?:pid|processPid|failedPid)"\s*:\s*(\d+)',signing)))
    with zipfile.ZipFile(work/f'java{j}.jar') as current, zipfile.ZipFile(repo/f'.work/arena-candidates-20261127/java{j}.jar') as old:
        a,b = set(current.namelist()),set(old.namelist())
        changed = [name for name in sorted(a|b) if name not in a or name not in b or current.read(name) != old.read(name)]
    assert changed == ['dev/stargenesis/paper/ProtocolMenu$ProtocolHolder.class', 'dev/stargenesis/paper/ProtocolMenu.class'], changed
    builds[str(j)] = dict(counts=counts,plugin_sha256=sha(work/f'java{j}.jar'),signing_and_interoperability=85,changed_jar_entries=changed)
assert sha(repo/'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar') == builds['21']['plugin_sha256']
assert '# pass 50' in (work/'node.log').read_text() and '# fail 0' in (work/'node.log').read_text()
assert re.search(r'Ran 18 tests.*\n\nOK',(work/'python.log').read_text(),re.S)
assert (work/'boundaries.log').read_text().startswith('PASS:')
runtimes = []
for kind,attempt,prefix in [('paper','before','before'),('paper','01','paper'),('folia','01','folia')]:
    name = f'{kind}-{attempt}'; directory = work/name
    worker = json.loads((work/f'{name}-worker.json').read_text()); result = json.loads((work/f'{name}.json').read_text())
    pids.add(worker['worker_pid']); assert result['lifecycle'] == 'completed' and not result.get('cleanup_error')
    assert worker['exit_code'] == (1 if prefix == 'before' else 0)
    for lifecycle in result['lifecycles']:
        pids.add(lifecycle['pid']); assert lifecycle['exit_code'] == 0 or lifecycle['signal'] == 'SIGKILL'
    for suffix,filename in [('.json','result.json'),('-worker.json','worker.json'),('-worker.log','worker.log'),('-script.mjs','runtime-script.mjs')]: copy(work/f'{name}{suffix}',prefix+'/'+filename)
    for filename in ['server.log','commands.log','ops.json']: copy(directory/filename,prefix+'/'+filename)
    copy(directory/'plugins/StarGenesis/config.yml',prefix+'/config.yml')
    for path in (directory/'checkpoints').glob('*.state'): copy(path,prefix+'/checkpoints/'+path.name)
    assert sha(work/f'{name}-script.mjs') == result['script_sha256']
    assert sha(directory/'server.log') == result['server_log_sha256'] and sha(directory/'commands.log') == result['command_log_sha256']
    if prefix == 'before': assert not result['passed'] and result['plugin_sha256'] == sha(repo/'.work/arena-candidates-20261127/java21.jar')
    else:
        assert result['passed'] and result['plugin_sha256'] == builds['21']['plugin_sha256']
        runtimes.append(dict(kind=kind,checks=len(result['checks']),passed=True,command=worker['command']))
subprocess.run(['python3',str(dest/'review_chips.py')],check=True)
for record in runtimes: record['independent_review'] = json.loads((dest/record['kind']/'independent-review.json').read_text())
active = [pid for pid in sorted(pids) if Path(f'/proc/{pid}').exists()]; assert not active,active
summary = dict(phase='P4 current protocol chip menu state',checked_at=datetime.now(timezone.utc).isoformat(),
    base_commit=subprocess.check_output(['git','rev-parse','HEAD'],text=True).strip(),new_java_tests=0,
    changes=['Refresh the matching open chip menu only after a successful reset commit.',
             'Reload and validate chip state before unlock/equip/unequip; stale state refreshes the menu and requires a second click.',
             'Preserve stored bytes and held menus on read/write failures; keep additional unlocked protocols when applying the current action.'],
    compatibility='No persistence, wire, command, permission or budget format change; operations stay on the owning player thread. Existing explicit reset semantics remain.',
    builds=builds,node_tests=50,python_auditor_tests=18,module_boundaries='passed',runtime=runtimes,
    regression=json.loads((dest/'before/independent-review.json').read_text()),
    development_verification='The same Paper runtime script fails against the preceding frozen candidate JAR: after reset commits empty state, the held equip action resurrects both unlock and equipment. Fixed Paper/Folia runs pass. Existing full suites pass on each JDK; this menu wiring change adds runtime coverage instead of a mirrored unit test.',
    cleanup=dict(observed_pids=sorted(pids),all_observed_processes_exited=True),
    scope=['Two non-operator offline clients per server, actual menu clicks and same-server durable messages.',
           'Reset from unlocked/equipped menus, preserve the inbox/no-menu view, normal unlock/equip/unequip and sender/recipient denial.',
           'Read/write faults with retry, inner corruption rejected, externally replaced valid state detected even when the button action matches.',
           'Normal restart preserves equipment/other unlocks; owned-JVM SIGKILL preserves confirmed reset; independent binary envelope and payload decoding.'],
    limitations=['Offline clients on this shared Linux host do not constitute human, physical power-loss or target-hardware performance acceptance.',
                 'External checkpoint replacement is a controlled test fixture, not supported concurrent administrator editing. Prior proxy, cluster and performance matrices were not rerun.',
                 'P9 still lacks a published production atomic provider; real settlement stays disabled and the overall phase goal is incomplete.'],
    commands=dict(maven="JAVA_HOME=<jdk> PATH=<jdk>/bin:$PATH MAVEN_OPTS='-Xmx384m -XX:ActiveProcessorCount=2' sh mvnw -B -ntp '-DargLine=-Xmx192m -XX:ActiveProcessorCount=2' clean verify",
                  signing='SGDESIGN_JAVA=<jdk>/bin/java SGDESIGN_VALIDATOR_JAR=<frozen-jar> node --test scripts/design_exchange_interop.test.mjs scripts/organization_signer.test.mjs',
                  node='node --test scripts/server_benchmark.test.mjs scripts/protocol_proxy_smoke_helpers.test.mjs scripts/arena_review_sign.test.mjs scripts/design_exchange.test.mjs',
                  independent='python3 docs/evidence/p4/chip-menu-20261127/review_chips.py'))
summary['files'] = [dict(path=str(path.relative_to(repo)),sha256=sha(path),bytes=path.stat().st_size) for path in sorted(dest.rglob('*')) if path.is_file() and '__pycache__' not in path.parts]
(repo/'docs/evidence/p4/chip-menu-20261127.json').write_text(json.dumps(summary,ensure_ascii=False,indent=2)+'\n')
print(json.dumps(dict(files=len(summary['files']),builds=builds,runtime=runtimes),indent=2))
