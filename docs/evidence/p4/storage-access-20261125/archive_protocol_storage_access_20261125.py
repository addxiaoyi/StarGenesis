from pathlib import Path
import base64
import datetime
import hashlib
import importlib.util
import json
import re
import shutil
import subprocess
import sys
import uuid

sys.dont_write_bytecode = True
root = Path('/home/add/stargenesis')
work = root / '.work'
out = root / 'docs/evidence/p4/storage-access-20261125'
assert not out.exists() and not out.with_suffix('.json').exists()
sha = lambda path: hashlib.sha256(Path(path).read_bytes()).hexdigest()
expected = {21: '3ecfb561bdd2369bd8c46e654182dff72f27723b681beeac5a9f8d1fc80c6dc2',
            25: '76fffcc3c42074136a110eafc624a93f092daf521ff38550d6e2c4232ee94d83'}


def load(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def gone(pids):
    assert all(not Path('/proc', str(pid)).exists() for pid in pids), pids
    return sorted(set(pids))


copies = []


def copy(source, relative):
    source = Path(source)
    assert source.is_file(), source
    copies.append((source, out / relative, sha(source)))


builds = json.loads((work / 'protocol-storage-access-build-sequence-20261125.json').read_text())
state = json.loads((work / 'protocol-storage-access-runtime-sequence-20261125.json').read_text())
assert builds['lifecycle'] == state['lifecycle'] == 'completed' and builds['passed'] and state['passed']
gone([builds['worker_pid'], state['worker_pid']])
for name, digest in (builds['source_sha256'] | state['source_sha256']).items():
    assert sha(root / name) == digest
reviewer = load('protocol_storage_review', work / 'review_protocol_storage_access_20261125.py')
summary = {'phase': 'P4 inaccessible protocol outbox acknowledgement and retry',
           'created_at': datetime.datetime.now(datetime.timezone.utc).isoformat(),
           'implementation_commit': '33049be', 'base_commit': '20f346c',
           'new_tests': 11, 'targeted_tests': 50, 'node_tests': 49, 'builds': {}, 'runtime': [],
           'scope': [
               'Old frozen settlement-storage JAR lookup reports false absence under POSIX outbox search denial. '
               'Listing, writing and removal already reject the fault; no packet loss or overwrite is observed.',
               'The new outbox store uses checked absence and bounded reads for lookup, listing and duplicate saves. '
               'Only ProtocolRelayOutboxStore and its PendingRelay record differ from the prior JAR. Formats and original packet expiry are unchanged.',
               'Eleven new tests cover three denied directories, unreadable packets, readable/dangling symlinks, invalid sizes, '
               'directory substitutions and genuine first save. Permission faults are verified effective and always restored.',
               'Paper and Folia run on the shared host with offline players and real Velocity forwarding. A console-only '
               'test plugin transmits the exact captured signed packet through the production carrier while source storage is denied. '
               'This bypasses reading the unavailable source file; target validation and source acknowledgement callbacks are real.',
               'Three faults each show acknowledgement/dispatch read errors with no terminal player reply and preserved original packet. '
               'The target commits once, repeated acknowledgements do not duplicate it, automatic retry after repair removes the outbox, '
               'and clearing plus replay retains deduplication. Existing admission and target write-fault/SIGKILL checks also run.',
               'Local independent decoding verifies all snapshots and packet bodies, HMAC with temporary test keys, UUIDs and 120-second '
               'lifetimes. The portable auditor rechecks hashes and decoded content; excluded test keys prevent portable HMAC re-verification.',
               'The accidental broad Node run overlaps clean verify and records two failures, including a missing mutable target JAR. '
               'Its log is retained. Separate 49-test Node and sequential post-build 28-test signing runs on each JDK pass.',
               'Builds, probes and runtime checks overlap the frozen protocol-task P11 queue. No performance result for this new artifact. '
               'No real settlement, human, isolated/target-hardware or physical power-loss acceptance. JARs, configs, worlds and secrets are excluded.'
           ]}
for jdk, digest in expected.items():
    prefix = f'protocol-storage-access-java{jdk}-20261125'
    data = json.loads((work / f'{prefix}.json').read_text())
    assert data['counts'] == dict(tests=538, failures=0, errors=0, skipped=0)
    assert data['plugin_sha256'] == digest == sha(work / f'protocol-storage-access-java{jdk}.jar')
    assert data['signing_checks'] == 28 and data['signing_exit_code'] == 0
    assert set(data['changed_entries']) == {'dev/stargenesis/paper/ProtocolRelayOutboxStore.class',
                                           'dev/stargenesis/paper/ProtocolRelayOutboxStore$PendingRelay.class'}
    summary['builds'][str(jdk)] = data
    for suffix in ['.json', '-verify.log', '-signing.log']:
        copy(work / f'{prefix}{suffix}', f'java{jdk}{suffix}')
assert sha(root / 'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar') == expected[21]
assert len(state['runs']) == 2 and state['plugin_sha256'] == expected[21]
for run in state['runs']:
    assert run['passed'] and run['exit_code'] == 0 and run['checks'] == 50
    kind = run['kind']
    command = run['command']
    directory = Path(command[command.index('--directory') + 1])
    result_path = Path(command[command.index('--result') + 1])
    raw = json.loads(result_path.read_text())
    assert raw['passed'] and not raw.get('error') and all(raw['checks'].values())
    assert raw['plugin_jar_sha256'] == expected[21]
    assert raw['benchmark_script_sha256'] == sha(root / 'scripts/protocol_proxy_smoke.mjs')
    for name, value in raw['admission_fixture']['sources'].items():
        assert value == sha(root / 'scripts/fixtures/arena-input' / name)
    assert sha(directory / 'SgArenaInputFixture.jar') == raw['admission_fixture']['jar_sha256']
    pids = [run['worker_pid']]
    for process in list(raw['servers'].values()) + raw['intentional_restarts']:
        pids.append(process['pid'])
        assert sha(directory / process['log_file']) == process['log_sha256']
    assert all(process['exit_code'] == 0 for process in raw['servers'].values())
    assert len(raw['intentional_restarts']) == 1 and raw['intentional_restarts'][0]['signal'] == 'SIGKILL'
    config = (directory / 'hub_b/plugins/StarGenesis/config.yml').read_text()
    assert 'allow-real-settlement: false' in config
    secret = base64.b64decode(re.search(r'^    hub_a: "([^"]+)"$', config, re.M)[1], validate=True)
    def offline_uuid(name):
        digest = bytearray(hashlib.md5(('OfflinePlayer:' + name).encode()).digest())
        digest[6] = (digest[6] & 15) | 48
        digest[8] = (digest[8] & 63) | 128
        return str(uuid.UUID(bytes=bytes(digest)))
    admission = raw['protocol_task_admission']
    for field, player in [('sender_id', 'SgRelaySource'), ('recipient_id', 'SgRelayTarget'),
                          ('local_sender_id', 'SgProtocolLocal')]:
        assert admission[field] == offline_uuid(player)
    for flood, gate, limit in zip(admission['floods'], ['submissions', 'recipients', 'forwarding', 'notifications'], [4, 4, 16, 16]):
        assert flood == dict(gate=gate, attempts=2000, first_pending=limit, total_pending=limit + 1,
                             rejected=2000 - limit, executed=limit + 1)
    decoded = reviewer.review_storage(directory, raw, secret)
    portable = reviewer.review_storage(directory, raw)
    summary['runtime'].append({'kind': kind, 'passed': True, 'checks': len(raw['checks']),
                               'owned_pids_confirmed_exited': gone(pids), 'independent_review': decoded})
    path = work / f'protocol-storage-access-{kind}-independent-review-20261125.json'
    path.write_text(json.dumps(decoded, indent=2) + '\n')
    copy(path, kind + '/independent-review.json')
    path = work / f'protocol-storage-access-{kind}-portable-decoding-20261125.json'
    path.write_text(json.dumps(portable, indent=2) + '\n')
    copy(path, kind + '/portable-decoding.json')
    assert not list((directory / 'hub_a/plugins/StarGenesis/protocol-relay/outbox').glob('*.bin'))
    for path in (directory / 'protocol-task-checkpoints').glob('*.state'):
        copy(path, kind + '/protocol-task-checkpoints/' + path.name)
    copy(result_path, kind + '/result.json')
    copy(work / f'{directory.name}-launch.log', kind + '/launch.log')
    for path in directory.glob('*.log'):
        copy(path, kind + '/logs/' + path.name)

queue = json.loads((work / 'p11-protocol-tasks-sequence-20261125.json').read_text())
pid = queue['worker_pid']; proc = Path('/proc', str(pid), 'stat')
queue_identity = proc.exists() and int(proc.read_text().split()[21]) == 254344719
assert queue_identity and queue['lifecycle'] == 'running'
for name, digest in queue['frozen_tools'].items():
    assert sha(name) == digest
assert sha(work / 'p11-protocol-tasks-java21.jar') == queue['plugin_sha256']
overlap = {'recorded_at': datetime.datetime.now(datetime.timezone.utc).isoformat(),
           'build_sequence': builds, 'runtime_sequence': state,
           'performance_queue_snapshot': queue, 'performance_worker_identity_matches': queue_identity,
           'note': 'Include protocol outbox build/probe/runtime loads, including the invalid overlapping broad Node run, '
                   'in the final frozen protocol-task P11 archive. The new JAR has no performance result.'}
overlap_path = work / 'p11-protocol-tasks-overlap-protocol-storage-access-20261125.json'
assert not overlap_path.exists(); overlap_path.write_text(json.dumps(overlap, indent=2) + '\n')
copy(overlap_path, 'overlap.json')
for name in ['protocol-storage-access-build-sequence-20261125.json', 'protocol-storage-access-runtime-sequence-20261125.json',
             'protocol-storage-access-runtime-launch-20261125.json', 'verify_protocol_storage_access_20261125.py',
             'run_protocol_storage_access_runtime_20261125.py', 'archive_protocol_storage_access_20261125.py']:
    copy(work / name, name)
copy(work / 'review_protocol_storage_access_20261125.py', 'independent-review.py')
copy(work / 'audit_protocol_storage_access_20261125.py', 'portable-auditor.py')
for name in ['ProtocolStorageAccessProbe.java', 'before-probe.log', 'after-probe.log', 'targeted-java21.log',
             'node-tests.log', 'initial-combined-node-tests.log', 'node-run-correction.json', 'boundaries.log']:
    copy(work / 'protocol-storage-access-20261125' / name, 'probe/' + name)
sources = set(builds['source_sha256']) | set(state['source_sha256']) | {
    'stargenesis-paper/src/main/java/dev/stargenesis/paper/' + name + '.java'
    for name in ['BoundedFileReader', 'ProtocolNetworkService', 'ProtocolRelayPacketCodec', 'ProtocolRelayAcknowledgementCodec',
                 'PlayerStateFileStore', 'ProtocolInboxCheckpointCodec', 'ProtocolInboxCheckpoint']}
for name in sorted(sources):
    assert subprocess.check_output(['git', 'show', '33049be:' + name], cwd=root) == (root / name).read_bytes()
    copy(root / name, 'source/' + name)
for source, target, digest in copies:
    assert sha(source) == digest
    target.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(source, target)
summary['files'] = {str(path.relative_to(out)): sha(path) for path in sorted(out.rglob('*')) if path.is_file()}
(out / 'manifest.json').write_text(json.dumps(summary['files'], indent=2) + '\n')
out.with_suffix('.json').write_text(json.dumps(summary, indent=2) + '\n')
auditor = load('protocol_storage_portable', work / 'audit_protocol_storage_access_20261125.py')
summary['portable_audit'] = auditor.audit(out.with_suffix('.json'))
out.with_suffix('.json').write_text(json.dumps(summary, indent=2) + '\n')
print(json.dumps(summary['portable_audit']))
