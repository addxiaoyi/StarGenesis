#!/usr/bin/env python3
"""Verify the exact production ownership guard against a live member with no quorum.

The probe connects directly to the sole surviving mTLS member, so failure cannot come
from the fault proxy selecting a stopped member. An empty compare-only transaction is
a negative control: etcd serves it from local state even when it cannot confirm ownership.
"""
import argparse
import json
import os
from pathlib import Path
import signal
import subprocess
import time
import traceback
import xml.etree.ElementTree as ET

from arena_cluster_faults import Cluster, Probe, encoded, request, sha, wait_owner


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ('etcd', 'java', 'plugin-jar', 'directory', 'result'):
        parser.add_argument('--' + name, required=True)
    args = parser.parse_args()
    directory, output = Path(args.directory).resolve(), Path(args.result).resolve()
    if directory.exists() or output.exists():
        raise ValueError('Use fresh working and result paths')
    directory.mkdir(parents=True)
    result = {'passed': False, 'checks': {}, 'worker_pid': os.getpid(), 'started_at': time.time(),
              'plugin_sha256': sha(args.plugin_jar), 'script_sha256': sha(__file__),
              'harness_sha256': sha(Path(__file__).with_name('arena_cluster_faults.py')),
              'scope': 'Exact production ArenaClusterStore, three owned mTLS etcd members and one Java probe. '
                       'Shared local host; not Minecraft clients, physical power loss or performance acceptance.'}
    cluster, probe = None, None

    def check(name, condition=True):
        result['checks'][name] = bool(condition)
        if not condition:
            raise AssertionError(name)

    def terminate(_signal, _frame):
        raise SystemExit('Owned quorum-read test was terminated')

    signal.signal(signal.SIGTERM, terminate)
    signal.signal(signal.SIGINT, terminate)
    try:
        report = next(Path('stargenesis-paper/target/surefire-reports').glob('TEST-*.xml'))
        properties = {prop.attrib['name']: prop.attrib['value'] for prop in ET.parse(report).findall('.//property')}
        dependencies = [path for path in properties['java.class.path'].split(os.pathsep) if path.endswith('.jar')]
        classes = directory / 'probe-classes'
        classes.mkdir()
        classpath = os.pathsep.join([str(Path(args.plugin_jar).resolve()), str(classes), *dependencies])
        fixture = Path('scripts/fixtures/ArenaClusterProbe.java')
        result['fixture_sha256'] = sha(fixture)
        subprocess.run([str(Path(args.java).with_name('javac')), '-proc:none', '-cp', classpath,
                        '-d', str(classes), str(fixture)], check=True)
        cluster = Cluster(args.etcd, directory / 'etcd', tls=True)
        result['cluster'] = cluster.metadata()
        endpoint = 'https://127.0.0.1:' + str(cluster.members[2]['client_port'])
        result['probe_endpoint'] = endpoint
        probe = Probe(args.java, classpath, 'hub_a', cluster, directory, endpoint=endpoint)
        acquired_at = time.monotonic()
        check('healthy_quorum_acquires_owner', probe.command('POLL') == 'hub_a|true|0')
        key = '/stargenesis/arena/fault_test/owner'
        before = request(endpoint, 'kv/range', {'key': encoded(key)}, context=cluster.tls_context)['kvs'][0]
        probe.command('GUARD')
        check('healthy_quorum_validates_owner')
        cluster.control({'action': 'lose-quorum'})
        local = request(endpoint, 'kv/range', {'key': encoded(key), 'serializable': True},
                        context=cluster.tls_context)['kvs'][0]
        check('sole_live_member_still_serves_unchanged_local_owner', local == before)
        control = request(endpoint, 'kv/txn', {
            'compare': [{'key': encoded(key), 'target': 'VALUE', 'result': 'EQUAL', 'value': before['value']}],
            'success': [], 'failure': []}, context=cluster.tls_context)
        result['empty_transaction_control'] = control
        check('empty_comparison_succeeds_without_quorum_negative_control', control.get('succeeded') is True)
        # Start well before the production guard's five-second lease renewal interval.
        # Otherwise a failed keepalive could conceal a broken ownership transaction.
        elapsed = time.monotonic() - acquired_at
        result['seconds_from_acquisition_start_to_quorum_guard'] = elapsed
        if elapsed >= 3:
            raise AssertionError('Cannot distinguish ownership guard from lease keepalive; preserve and rerun')
        started = time.monotonic()
        response = probe.command('GUARD', error=True)
        result['quorum_guard_error'] = response
        result['quorum_guard_seconds'] = time.monotonic() - started
        check('ownership_guard_rejects_live_member_without_quorum', response.startswith('ERROR IOException '))
        revoked = probe.command('GUARD', error=True)
        result['second_guard_error'] = revoked
        check('failed_quorum_read_revokes_local_ownership', 'Arena cluster ownership is unavailable' in revoked)
        cluster.control({'action': 'restore-quorum'})
        wait_owner(probe, 'hub_a')
        after = request(endpoint, 'kv/range', {'key': encoded(key)}, context=cluster.tls_context)['kvs'][0]
        probe.command('GUARD')
        check('recovery_acquires_new_token_and_lease_before_reads', before['value'] != after['value']
              and before['lease'] != after['lease'])
        result['passed'] = True
    except BaseException as failure:
        result['error'] = ''.join(traceback.format_exception(failure))
    finally:
        # Restore paused members before attempting lease revocation in probe.close().
        if cluster:
            try:
                cluster.control({'action': 'restore-quorum'})
            except Exception as failure:
                result.setdefault('cleanup_errors', []).append(str(failure))
                result['passed'] = False
        if probe:
            try:
                result['probe'] = probe.close()
            except Exception as failure:
                if probe.child.poll() is None:
                    probe.child.kill()
                probe.child.wait(timeout=5)
                result['probe'] = {'pid': probe.child.pid, 'exit_code': probe.child.returncode}
                result.setdefault('cleanup_errors', []).append(str(failure))
                result['passed'] = False
        if cluster:
            result['faults'] = cluster.history
            result['members'] = cluster.close()
        result['finished_at'] = time.time()
        output.parent.mkdir(parents=True, exist_ok=True)
        output.write_text(json.dumps(result, indent=2) + '\n')
        print(json.dumps(result))
    return 0 if result['passed'] else 1


if __name__ == '__main__':
    raise SystemExit(main())
