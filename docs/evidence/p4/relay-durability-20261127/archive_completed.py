"""Archive this completed batch once. Later reviews use portable_audit.py only."""
from datetime import datetime, timezone
import hashlib
import importlib.util
import json
from pathlib import Path
import re
import shutil
import subprocess
import sys

sys.dont_write_bytecode = True
REPO = Path(__file__).resolve().parents[2]
WORK = Path(__file__).resolve().parent
DEST = REPO / 'docs/evidence/p4/relay-durability-20261127'


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def write(path, data):
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2) + '\n')


def copy(path, name):
    target = DEST / name
    target.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(path, target)


def module(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    loaded = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(loaded)
    return loaded


head = subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=REPO, text=True).strip()
assert head.startswith('61431aa')
production = subprocess.check_output(['git', 'rev-parse', 'f17a7f4'], cwd=REPO, text=True).strip()
assert not subprocess.check_output(['git', 'diff', production, head, '--', 'stargenesis-*'], cwd=REPO).strip()
builds = json.loads((WORK / 'builds.json').read_text())
plan = json.loads((WORK / 'plan.json').read_text())
assert builds['passed'] and plan['base_commit'] == builds['source_parent']
assert all(c['returncode'] == 0 for c in builds['commands'])
source_files = json.loads((WORK / 'source-files.json').read_text())
for name, digest in source_files.items():
    assert sha(REPO / name) == digest
    assert (REPO / name).read_bytes() == subprocess.check_output(['git', 'show', head + ':' + name], cwd=REPO)
for task in plan['tasks']:
    result = json.loads((WORK / (task + '.json')).read_text())
    review = json.loads((WORK / (task + '-independent-review.json')).read_text())
    assert result['passed'] and review['passed'] and review['hmac_verified_locally']
observer = json.loads((WORK / 'observed-owned-processes.json').read_text())
assert observer['finished_at'] and not observer['still_running']
resumed = json.loads((WORK / 'observed-owned-processes-resumed.json').read_text())
assert resumed['finished_at'] and not resumed['still_running']
DEST.mkdir(parents=True, exist_ok=False)
for name in source_files:
    copy(REPO / name, 'source/' + name)
for name in ['stargenesis-paper/src/main/resources/config.yml',
             'stargenesis-paper/src/test/java/dev/stargenesis/paper/RelayStoragePathsTest.java',
             'stargenesis-paper/src/test/java/dev/stargenesis/paper/ProtocolRelayOutboxStoreTest.java',
             'stargenesis-paper/src/test/java/dev/stargenesis/paper/FactoryRelayOutboxStoreTest.java']:
    copy(REPO / name, 'source/' + name)
reference = []
for name in subprocess.check_output(['git', 'ls-files'], cwd=REPO, text=True).splitlines():
    if name == 'pom.xml' or name.startswith('stargenesis-') and ('/src/main/' in name or name.endswith('/pom.xml')):
        assert (REPO / name).read_bytes() == subprocess.check_output(['git', 'show', head + ':' + name], cwd=REPO)
        reference.append({'path': name, 'sha256': sha(REPO / name), 'bytes': (REPO / name).stat().st_size})
write(DEST / 'source-reference.json', {'commit': production, 'files': reference})
(DEST / 'change.patch').write_bytes(subprocess.check_output(['git', 'show', '--format=fuller', '--binary', production], cwd=REPO))
(DEST / 'harness-change.patch').write_bytes(subprocess.check_output(['git', 'show', '--format=fuller', '--binary', head], cwd=REPO))
for name in ['builds.json', 'build_all.py', 'class-diff.json', 'source-files.json', 'plan.json', 'run_check.py',
             'stage_review.py', 'observe_owned.py', 'observed-owned-processes.json', 'observed-owned-processes-resumed.json',
             'plan-initial.json', 'review_syscalls.py',
             'portable_audit.py', 'archive_completed.py', 'negative_review.py', 'render_docs.py', 'boundaries.log', 'python.log',
             'version-java21.log', 'version-java25.log', 'verify-java21.log', 'verify-java25.log',
             'node-java21.log', 'node-java25.log']:
    copy(WORK / name, name)
for path in (WORK / 'pre-correction').iterdir():
    copy(path, 'pre-correction/' + path.name)
for path in (WORK / 'review').glob('*.py'):
    copy(path, 'review/' + path.name)
pids = {builds['coordinator_pid'], *[c['pid'] for c in builds['commands']], *[int(pid) for pid in observer['observed']]}
pids.update(int(pid) for pid in resumed['observed'])
natives = {}
native = module('review_syscalls', WORK / 'review_syscalls.py')
for version in ['21', '25']:
    assert sha(WORK / f'java{version}/plugin.jar') == builds['builds'][version]['plugin_sha256']
    assert sha(WORK / f'java{version}/sdk.jar') == builds['builds'][version]['sdk_sha256']
    for name in ['RelayOutboxDurabilityTest', 'RelayStoragePathsTest', 'ProtocolRelayOutboxStoreTest', 'FactoryRelayOutboxStoreTest']:
        report = WORK / f'java{version}/reports/stargenesis-paper/TEST-dev.stargenesis.paper.{name}.xml'
        copy(report, f'java{version}/reports/' + report.name)
    folder = WORK / f'syscalls-java{version}'
    result = json.loads((folder / 'result.json').read_text())
    assert result['passed'] and len(result['cases']) == 30
    pids.update(c['pid'] for c in result['commands'])
    for path in folder.rglob('*'):
        if path.is_file() and path.suffix in ['.json', '.stdout', '.stderr', '.strace', '.bin']:
            copy(path, f'syscalls-java{version}/' + str(path.relative_to(folder)))
    natives[version] = native.review(DEST / f'syscalls-java{version}', builds['builds'][version]['plugin_sha256'],
        sha(REPO / 'scripts/relay_outbox_durability_faults.py'), sha(REPO / 'scripts/fixtures/RelayOutboxDurabilityProbe.java'))
reports = {}
secrets = []
failed = json.loads((WORK / 'cluster-paper-01.json').read_text())
assert not failed['passed'] and len(failed['checks']) == 13 and 'current.seen' in failed['error']
failed_worker = json.loads((WORK / 'cluster-paper-01-worker.json').read_text())
assert failed_worker['exit_code'] == 1
pids.update([failed_worker['coordinator_pid'], failed_worker['worker_pid']])
for suffix, name in [('.json', 'result.json'), ('-worker.json', 'worker.json'), ('-worker.log', 'worker.log')]:
    copy(WORK / ('cluster-paper-01' + suffix), 'attempts/cluster-paper-01/' + name)
for record in [*failed['servers'].values(), *failed['intentional_restarts']]:
    pids.add(record['pid'])
    assert record['exit_code'] == 0
    path = WORK / 'cluster-paper-01' / record['log_file']
    assert sha(path) == record['log_sha256']
    copy(path, 'attempts/cluster-paper-01/' + record['log_file'])
for member in failed['cluster_cleanup']['closed']:
    pids.add(member['pid'])
    copy(Path(member['log']), 'attempts/cluster-paper-01/etcd/' + Path(member['log']).name)
config = (WORK / 'cluster-paper-01/hub_a/plugins/StarGenesis/config.yml').read_text()
failed_secret, = re.findall(r'^    hub_b: "([A-Za-z0-9+/=]+)"$', config, re.M)
secrets.append(failed_secret.encode())
for task, command in plan['tasks'].items():
    prefix = 'proxy/' + task
    worker = json.loads((WORK / (task + '-worker.json')).read_text())
    raw = json.loads((WORK / (task + '.json')).read_text())
    local = json.loads((WORK / (task + '-independent-review.json')).read_text())
    reports[task] = local
    pids.update([worker['coordinator_pid'], worker['worker_pid']])
    assert worker['exit_code'] == 0 and raw['plugin_jar_sha256'] == builds['builds']['21']['plugin_sha256']
    for record in [*raw['servers'].values(), *raw['intentional_restarts']]:
        pids.add(record['pid'])
    for member in raw.get('cluster_cleanup', {}).get('closed', []):
        pids.add(member['pid'])
    for path in (WORK / 'review' / task).rglob('*'):
        if path.is_file() and '__pycache__' not in path.parts:
            copy(path, prefix + '/' + str(path.relative_to(WORK / 'review' / task)))
    for suffix, name in [('-worker.json', 'worker.json'), ('-worker.log', 'worker.log'),
                         ('-independent-review.json', 'independent-review-local.json'), ('-review-01.log', 'independent-review-local.log')]:
        copy(WORK / (task + suffix), prefix + '/' + name)
    config = (WORK / task / 'hub_a/plugins/StarGenesis/config.yml').read_text()
    secret, = re.findall(r'^    hub_b: "([A-Za-z0-9+/=]+)"$', config, re.M)
    secrets.append(secret.encode())
    for server in ['hub_a', 'hub_b']:
        source = WORK / task / server
        config = (source / 'plugins/StarGenesis/config.yml').read_text()
        assert 'allow-real-settlement: false' in config
        output = DEST / prefix / server / 'config-redacted.yml'
        output.parent.mkdir(parents=True, exist_ok=True)
        output.write_text(config.replace(secret, 'EPHEMERAL_LOCAL_TEST_KEY_OMITTED'))
        for name in ['server.properties', 'ops.json']:
            copy(source / name, prefix + '/' + server + '/' + name)
    if task.startswith('cluster-'):
        for path in (WORK / (task + '-etcd') / 'tls').glob('*.crt'):
            copy(path, prefix + '/etcd/public-certificates/' + path.name)
assert not [pid for pid in pids if Path('/proc', str(pid)).exists()]
for path in DEST.rglob('*'):
    if path.is_file():
        data = path.read_bytes()
        assert all(secret not in data for secret in secrets), path
        assert not re.search(rb'-----BEGIN (?:RSA |EC |ENCRYPTED )?PRIVATE KEY-----', data), path
        assert path.suffix not in ['.key', '.p12', '.jar', '.class']
summary = {
    'source_commit': production, 'harness_commit': head, 'source_parent': builds['source_parent'], 'archived_at': datetime.now(timezone.utc).isoformat(),
    'builds': builds['builds'], 'maven_tests_per_jdk': 923, 'node_tests_per_jdk': 135, 'python_tests': 32,
    'syscall_cases_per_jdk': 30, 'native_review': natives, 'proxy_checks': sum(r['checks'] for r in reports.values()),
    'independent': {'snapshot_count': sum(r['snapshot_count'] for r in reports.values()),
        'packet_count': sum(r['packet_count'] for r in reports.values()), 'all_original_packets_hmac_verified_locally': True,
        'portable_rechecks_without_keys': True, 'matching_final_factory_state': True, 'matching_cluster_snapshot_semantics': True},
    'cleanup': {'recorded_pids': sorted(pids), 'all_recorded_pids_exited': True},
    'scope': [
        'POSIX directory durability and uncertain-commit fencing for P4, P6 and P8 source outboxes.',
        'Each JDK: 923 Maven, 135 Node/signing/mTLS, 30 actual Linux syscall cases across three outbox domains.',
        'Native faults use packaged classes and bounded raw fixture bytes; no transport or Minecraft feedback is tested by that probe.',
        'Java 21 Paper/Folia with real Velocity: protocol 77, factory 77, arena cluster 41 checks per server flavor; offline clients.',
        'Independent native trace/byte review plus 260 proxy snapshots and 56 signed packets; HMAC checked locally, keys omitted from portable archive.',
        'The Java 21 native driver originally treated JVM hsperfdata cleanup as an outbox mutation. Scope corrected to outbox paths; completed cases not rerun; incomplete attempt retained.',
        'First Paper cluster attempt stopped after 13 checks at a fixed-1200-ms retry observation. Harness now awaits three distinct retries within six seconds each while checking original bytes and held capacity. Failed run retained; four passed protocol/factory runs not repeated; production JAR unchanged.',
        'Already queued/in-flight transport may finish after an outbox is paused. Restart requires repairing storage and checking original operation state.',
        'No in-Minecraft uncertain-fsync scenario, physical power loss, non-POSIX directory guarantee, candidate performance or Java 25 real-server result.',
        'Shared ecology, factory checkpoint/receipt/WAL and arena room stores are outside this durability change.',
        'Humans, organization/key custody, independent publishers, atomic production settlement, target hardware and formal release remain open; real settlement is disabled.',
    ],
}
summary['files'] = [{'path': str(path.relative_to(DEST)), 'sha256': sha(path), 'bytes': path.stat().st_size}
                    for path in sorted(DEST.rglob('*')) if path.is_file()]
manifest = DEST.with_suffix('.json')
write(manifest, summary)
subprocess.run(['python3', '-B', str(DEST / 'portable_audit.py'), str(manifest)], check=True, cwd='/')
print(json.dumps({'files': len(summary['files']), 'pids_exited': len(pids), 'manifest': str(manifest)}))
