"""Freeze current-candidate recovery evidence; invoke from the repository root before committing."""
from pathlib import Path
from datetime import datetime, timezone
import hashlib
import json
import shutil
import subprocess

REPO = Path.cwd()
WORK = REPO / '.work/candidate-acceptance-20261127'
DEST = REPO / 'docs/evidence/p11/candidate-recovery-20261127'
DEST.mkdir(parents=True, exist_ok=True)


def sha(path): return hashlib.sha256(path.read_bytes()).hexdigest()


def copy(path, name):
    target = DEST / name
    target.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(path, target)


plan = json.loads((WORK / 'plan.json').read_text())
head = subprocess.check_output(['git', 'rev-parse', 'HEAD'], text=True).strip()
assert head == plan['base_commit']
build_path = REPO / 'docs/evidence/p10/library-20261127.json'
build = json.loads(build_path.read_text())
for version, expected in plan['plugin'].items():
    assert sha(WORK / f'java{version}.jar') == build['builds'][version]['plugin_sha256'] == expected
assert sha(REPO / 'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar') == plan['plugin']['21']
legacy = sha(WORK / 'legacy.jar')
assert legacy == '488a187473743e2ea07524d770ad05158ba1ee8696dd2cc73f040b710c822e7f'
tracked = subprocess.check_output(['git', 'ls-files'], text=True).splitlines()
production = []
for name in tracked:
    if (name.startswith('stargenesis-') and ('/src/main/' in name or name.endswith('/pom.xml'))) or name == 'pom.xml':
        data = subprocess.check_output(['git', 'show', head + ':' + name])
        assert (REPO / name).read_bytes() == data, name
        production.append(dict(path=name, sha256=sha(REPO / name), bytes=len(data)))
(DEST / 'production-source-reference.json').write_text(json.dumps(dict(commit=head, files=production), indent=2) + '\n')
source_names = [
    'scripts/player_state_recovery_smoke.mjs', 'scripts/server_benchmark.mjs',
    'scripts/protocol_proxy_smoke_helpers.mjs', 'scripts/arena_cluster_faults.py',
    'scripts/arena_cluster_read_fence.py', 'scripts/fixtures/ArenaClusterProbe.java',
    *['stargenesis-paper/src/main/java/dev/stargenesis/paper/' + n + '.java' for n in [
        'PlayerStateStore', 'PlayerStateFileStore', 'LaboratoryMenu', 'LaboratorySession',
        'BlueprintEditorMenu', 'BlueprintAssemblyMenu', 'ProgramEditorMenu', 'ProtocolMenu',
        'ProtocolInboxMenu', 'ProtocolInboxStore', 'EcosystemMenu', 'ArenaRulesetMenu',
        'ArenaClusterStore', 'ArenaClusterSettings', 'ArenaRoomCheckpointCodec', 'ArenaRoom',
        'ArenaMatchService', 'PublishedDesignStore']],
    'stargenesis-paper/src/main/resources/config.yml',
    'stargenesis-design/src/main/resources/examples/arena_ruleset-v2.json',
    'stargenesis-design/src/main/java/dev/stargenesis/design/DesignCodec.java',
    'stargenesis-sim/src/main/java/dev/stargenesis/sim/ArenaMatchWorld.java']
for name in source_names: copy(REPO / name, 'source/' + name)
for name in ['plan.json', 'run_check.py', 'archive.py', 'review-player-01.log', 'review-etcd-01.log']:
    copy(WORK / name, name)
for path in (WORK / 'review').glob('*.py'): copy(path, path.name)

groups = {name: set() for name in ['coordinators', 'workers', 'server_jvms', 'probe_jvms', 'etcd_members']}
runtime = []
attempts = []
for name, command in plan['tasks'].items():
    worker = json.loads((WORK / (name + '-worker.json')).read_text())
    result = json.loads((WORK / (name + '.json')).read_text())
    assert worker['command'] == command
    assert worker['exit_code'] == (0 if result['passed'] else 1)
    groups['coordinators'].add(worker['coordinator_pid'])
    groups['workers'].add(worker['worker_pid'])
    frozen = WORK / (name + '-' + Path(command[1]).name)
    assert sha(frozen) == worker['script_sha256'] == result['script_sha256']
    if name.startswith('player-'):
        prefix = result['kind'] if result['passed'] else 'attempts/' + name
        assert result['plugin_sha256'] == plan['plugin']['21'] and result['legacy_plugin_sha256'] == legacy
        assert result['lifecycle'] == 'completed' and not result.get('cleanup_error')
        if result['passed']:
            assert len(result['checks']) == 59 and all(result['checks'].values()) and len(result['checkpoints']) == 25
            assert sha(frozen) == sha(REPO / command[1])
        else:
            assert name == 'player-paper-01' and 'Gray Stained Glass Pane' in result['error']
        for life in result['lifecycles']:
            groups['server_jvms'].add(life['pid'])
            assert life['exit_code'] == 0 or life['signal'] == 'SIGKILL'
        for filename, key in [('server.log', 'server_log_sha256'), ('commands.log', 'command_log_sha256')]:
            assert sha(WORK / name / filename) == result[key]
            copy(WORK / name / filename, prefix + '/' + filename)
        for filename in ['server.properties', 'ops.json']:
            copy(WORK / name / filename, prefix + '/' + filename)
        config = WORK / name / 'plugins/StarGenesis/config.yml'
        assert 'allow-real-settlement: false' in config.read_text()
        copy(config, prefix + '/config.yml')
        for folder in ['checkpoints', 'legacy-playerdata']:
            for path in (WORK / name / folder).glob('*'):
                if path.is_file(): copy(path, prefix + '/' + folder + '/' + path.name)
    else:
        prefix = name
        version = name[-2:]
        assert result['passed'] and all(result['checks'].values())
        assert len(result['checks']) == (16 if '-store-' in name else 7)
        assert result['plugin_sha256'] == plan['plugin'][version]
        assert result['fixture_sha256'] == sha(REPO / 'scripts/fixtures/ArenaClusterProbe.java')
        assert result['cluster']['etcd_sha256'] == sha(REPO / '.work/etcd-tools-validated/etcd')
        for probe in result.get('probes', [result['probe']] if 'probe' in result else []):
            groups['probe_jvms'].add(probe['pid']); assert probe['exit_code'] == 0 and not probe.get('cleanup_error')
        for member in result['members']:
            groups['etcd_members'].add(member['pid']); assert member['exit_code'] is not None
            assert sha(Path(member['log'])) == member['sha256']
            copy(Path(member['log']), prefix + '/etcd/' + Path(member['log']).name)
        for path in (WORK / name).glob('*.probe.*'): copy(path, prefix + '/' + path.name)
        for path in (WORK / name / 'hub_a-published').rglob('*.json'):
            copy(path, prefix + '/' + str(path.relative_to(WORK / name)))
        # Only public certificates; no private keys, keystores or environment secrets.
        for path in (WORK / name / 'etcd/tls').glob('*.crt'):
            copy(path, prefix + '/etcd/public-certificates/' + path.name)
    for suffix, filename in [('.json', 'result.json'), ('-worker.json', 'worker.json'), ('-worker.log', 'worker.log')]:
        copy(WORK / (name + suffix), prefix + '/' + filename)
    copy(frozen, prefix + '/runtime-script' + frozen.suffix)
    item = dict(task=name, passed=result['passed'], checks=len(result['checks']), command=command, archive=prefix)
    if result['passed']: runtime.append(item)
    else:
        item['error'] = result['error']
        item['reason'] = 'Initial UI adapter expected an empty string in old unused slots; the real legacy item is Gray Stained Glass Pane. Final adapter explicitly checks the two-node starter, new page controls and documented navigation/sharing lore. Migrated field bytes still must match exactly. No production change.'
        attempts.append(item)

for script in ['review_candidate.py', 'review_etcd.py']:
    subprocess.run(['python3', str(DEST / script)], check=True)
cleanup = {name: sorted(pids) for name, pids in groups.items()}
active = [pid for pids in groups.values() for pid in pids if Path('/proc', str(pid)).exists()]
assert not active, active
cleanup['all_observed_processes_exited'] = True
summary = dict(
    phase='Current candidate P1-P5/P7 personal recovery and P8 distributed store regression',
    checked_at=datetime.now(timezone.utc).isoformat(), base_commit=head,
    production_code_changed=False, plugin_sha256=plan['plugin'], legacy_plugin_sha256=legacy,
    build_evidence=dict(path=str(build_path.relative_to(REPO)), sha256=sha(build_path),
                        builds=build['builds'], node_tests=50, python_auditor_tests=18,
                        note='Same exact JARs; previous 870-test/85-signing-check runs per JDK are referenced, not rerun.'),
    source_reference='production-source-reference.json', runtime=runtime, attempts=attempts,
    player_review=json.loads((DEST / 'independent-review.json').read_text()),
    etcd_review=json.loads((DEST / 'independent-etcd-review.json').read_text()), cleanup=cleanup,
    harness_changes=[
        'Persist legacy/migrated/committed/recovered menu views, genuine old NBT and 25 successful-run checkpoints per server.',
        'Allow only explicitly checked navigation/sharing UI additions while retaining byte-identical PDC-field migration and exact committed-to-recovered UI.',
        'Pace menu/chat commands to respect current player admission limits.'],
    limitations=[
        'Paper/Folia use Java 21 and offline clients. Java 25 coverage here is the real-etcd store and quorum-read probes.',
        'Shared-host runs overlapped; correctness evidence supplies no target-hardware or isolated-performance conclusion.',
        'Only owned server JVM SIGKILL and controlled filesystem faults, not machine power loss or parent-directory durability.',
        'Independent grid replay, design/content/checkpoint hashes and ecology conservation; ecology evolution is not independently simulated.',
        'Etcd review checks command traces and snapshots; authoritative HTTP comparisons and lease/token replacement remain runtime-harness assertions.',
        'No current-candidate proxy/endurance/provider/runtime acceptance is inferred from these store probes.',
        'Human usability, production identity/key custody, published atomic P9 provider, physical faults, target hardware and formal release remain open. Real settlement remains disabled.'])
summary['files'] = [dict(path=str(path.relative_to(REPO)), sha256=sha(path), bytes=path.stat().st_size)
                    for path in sorted(DEST.rglob('*')) if path.is_file() and '__pycache__' not in path.parts]
output = DEST.with_suffix('.json')
output.write_text(json.dumps(summary, ensure_ascii=False, indent=2) + '\n')
print(json.dumps(dict(files=len(summary['files']), bytes=sum(item['bytes'] for item in summary['files']),
                     checks=sum(item['checks'] for item in runtime), cleanup={k:len(v) for k,v in groups.items()}), indent=2))
