"""Review one candidate proxy run, optionally authenticating against its local-only test key."""
from pathlib import Path
import argparse
import base64
import hashlib
import importlib.util
import json
import re
import sys
sys.dont_write_bytecode = True


def module(name):
    spec = importlib.util.spec_from_file_location(name, Path(__file__).with_name(name + '.py'))
    result = importlib.util.module_from_spec(spec); spec.loader.exec_module(result); return result


def review(root, secret=None):
    root = Path(root)
    raw = json.loads((root / 'result.json').read_text())
    assert raw['passed'] and not raw.get('error') and all(raw['checks'].values())
    assert raw['plugin_jar_sha256'] == '807ed99692088efc586c3a008cc94b4843c7a39038cd57b24c4ae8d606baddf7'
    paths = module('binary-review')
    actor, other = paths.SENDER, paths.RECIPIENT
    mode = 'cluster' if 'cluster_cleanup' in raw else raw['relay_outbox_paths']['domain']
    for record in [*raw['servers'].values(), *raw['intentional_restarts']]:
        assert hashlib.sha256((root / record['log_file']).read_bytes()).hexdigest() == record['log_sha256']
        assert record['exit_code'] == 0 or record['signal'] == 'SIGKILL'
    assert len(raw['intentional_restarts']) == (3 if mode == 'factory' else 1)
    assert raw['intentional_restarts'][0]['signal'] == 'SIGKILL'
    for record in raw['servers'].values(): assert record['exit_code'] == 0 and record['signal'] is None
    submission = raw['submission_admission']
    assert (submission['actor_id'], submission['other_actor_id'], submission['attempts'],
            submission['first_actor_pending'], submission['total_pending_with_other_actor'],
            submission['rejected'], submission['executed_after_drain']) == (actor, other, 2000, 4, 5, 1996, 5)
    assert submission['outboxes_before'] == submission['outboxes_after']
    report = dict(passed=True, kind=raw['kind'], mode=mode, checks=len(raw['checks']),
                  lifecycles=len(raw['servers']) + len(raw['intentional_restarts']),
                  hmac_verified_locally=secret is not None)
    if mode == 'cluster':
        from review_cluster import review as review_cluster
        report['cluster'] = review_cluster(root, raw, secret)
        cleanup = raw['cluster_cleanup']
        assert cleanup['process_exit_code'] == 0 and len(cleanup['closed']) == 3
        for member in cleanup['closed']:
            assert member['exit_code'] is not None
            assert hashlib.sha256((root / 'etcd' / Path(member['log']).name).read_bytes()).hexdigest() == member['sha256']
        report.update(snapshot_count=8, packet_count=4)
    else:
        report['outbox'] = paths.review(root, raw, secret)
        report.update(snapshot_count=45, packet_count=9)
        if mode == 'protocol':
            report['snapshot_count'] += 18; report['packet_count'] += 3
            final = paths.protocol.inbox(root / f'hub_b/plugins/StarGenesis/player-state/{other}/protocol-inbox.state', other)
            # The initial 42/43 receipts can expire during the later fault matrix.
            assert final['entries'] == [] and 13 <= len(final['receipts']) <= 15
            for fault in raw['relay_outbox_paths']['faults']: assert fault['message_id'] in final['receipts']
            for packet in raw['protocol_task_admission']['packets']: assert packet['message_id'] in final['receipts']
            report['final_inbox'] = final
        else:
            factory = module('factory-path-review')
            report['factory_paths'] = factory.review(root, raw, secret)
            report['snapshot_count'] += report['factory_paths']['snapshot_files']
            report['packet_count'] += 2
            admission = raw['factory_target_admission']
            assert (admission['actor_id'], admission['other_actor_id'], admission['attempts'],
                    admission['first_actor_pending'], admission['total_pending_with_other_actor'],
                    admission['rejected'], admission['completed_after_drain']) == (actor, other, 2000, 4, 5, 1996, 5)
            encoded = base64.b64decode(admission['packet_base64'], validate=True)
            assert hashlib.sha256(encoded).hexdigest() == admission['packet_sha256']
            request = factory.packet(encoded, secret)
            assert request['id'] == admission['request_id'] and request['arguments'] == ['station', 'queue', 'factory:frame', '1', '1']
            assert int(admission['first_retry_seen_nanos']) < int(admission['next_retry_seen_nanos'])
            assert admission['checkpoint_before'] != admission['checkpoint_after']
            report['target_admission_packet'] = request; report['packet_count'] += 1
    return report


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('directory', type=Path)
    parser.add_argument('--local-config', type=Path)
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    secret = None
    if args.local_config:
        matches = re.findall(r'^    hub_b: "([A-Za-z0-9+/=]+)"$', args.local_config.read_text(), re.M)
        assert len(matches) == 1
        secret = base64.b64decode(matches[0], validate=True); assert len(secret) == 32
    result = review(args.directory, secret)
    args.output.write_text(json.dumps(result, indent=2) + '\n')
    print(json.dumps({k:result[k] for k in ['passed','kind','mode','checks','snapshot_count','packet_count','hmac_verified_locally']}))
