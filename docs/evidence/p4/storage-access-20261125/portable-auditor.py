"""Portable protocol outbox evidence review; archived keys are deliberately absent."""
from pathlib import Path
import hashlib
import importlib.util
import json
import sys
import uuid

sys.dont_write_bytecode = True


def audit(summary_path):
    summary_path = Path(summary_path)
    root = summary_path.with_suffix('')
    summary = json.loads(summary_path.read_text())
    manifest = json.loads((root / 'manifest.json').read_text())
    assert manifest == summary['files']
    for name, expected in manifest.items():
        path = root / name
        assert path.resolve().is_relative_to(root.resolve())
        assert hashlib.sha256(path.read_bytes()).hexdigest() == expected, name
    assert {str(p.relative_to(root)) for p in root.rglob('*') if p.is_file()} == set(manifest) | {'manifest.json'}
    spec = importlib.util.spec_from_file_location('protocol_storage_review', root / 'independent-review.py')
    review = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(review)
    for jdk in ['21', '25']:
        build = summary['builds'][jdk]
        assert build['counts'] == dict(tests=538, failures=0, errors=0, skipped=0)
        assert build['signing_checks'] == 28 and build['signing_exit_code'] == 0
        signing = (root / f'java{jdk}-signing.log').read_text()
        assert '# pass 28' in signing and '# fail 0' in signing
    node = (root / 'probe/node-tests.log').read_text()
    assert '# tests 49' in node and '# pass 49' in node and '# fail 0' in node
    focused = (root / 'probe/targeted-java21.log').read_text()
    assert 'Tests run: 50, Failures: 0, Errors: 0, Skipped: 0' in focused
    before = (root / 'probe/before-probe.log').read_text()
    after = (root / 'probe/after-probe.log').read_text()
    assert 'ack_lookup_under_fault=FALSE_ABSENT' in before
    assert 'ack_lookup_under_fault=REJECTED:AccessDeniedException' in after
    assert 'packet_preserved=true' in before and 'packet_preserved=true' in after
    total_snapshots = total_packets = checks = 0
    for record in summary['runtime']:
        kind = record['kind']
        raw = json.loads((root / kind / 'result.json').read_text())
        assert raw['passed'] and not raw.get('error') and all(raw['checks'].values())
        assert len(raw['checks']) == record['checks'] == 50
        assert raw['plugin_jar_sha256'] == summary['builds']['21']['plugin_sha256']
        assert raw['benchmark_script_sha256'] == manifest['source/scripts/protocol_proxy_smoke.mjs']
        for name, value in raw['admission_fixture']['sources'].items():
            assert value == manifest['source/scripts/fixtures/arena-input/' + name]
        for field, player in [('sender_id', 'SgRelaySource'), ('recipient_id', 'SgRelayTarget'),
                              ('local_sender_id', 'SgProtocolLocal')]:
            digest = bytearray(hashlib.md5(('OfflinePlayer:' + player).encode()).digest())
            digest[6] = (digest[6] & 15) | 48
            digest[8] = (digest[8] & 63) | 128
            assert raw['protocol_task_admission'][field] == str(uuid.UUID(bytes=bytes(digest)))
        for flood, gate, limit in zip(raw['protocol_task_admission']['floods'],
                                     ['submissions', 'recipients', 'forwarding', 'notifications'], [4, 4, 16, 16]):
            assert flood == dict(gate=gate, attempts=2000, first_pending=limit, total_pending=limit + 1,
                                 rejected=2000 - limit, executed=limit + 1)
        decoded = review.review_storage(root / kind, raw)
        saved = json.loads(json.dumps(record['independent_review']))
        for packet in saved['packets']:
            assert packet['hmac_verified_against_temporary_local_test_key'] is True
            packet['hmac_verified_against_temporary_local_test_key'] = False
        assert decoded == saved
        assert decoded == json.loads((root / kind / 'portable-decoding.json').read_text())
        logs = []
        for process in list(raw['servers'].values()) + raw['intentional_restarts']:
            log = root / kind / 'logs' / process['log_file']
            assert hashlib.sha256(log.read_bytes()).hexdigest() == process['log_sha256']
            logs.append(log.read_text())
        assert all(process['exit_code'] == 0 for process in raw['servers'].values())
        assert len(raw['intentional_restarts']) == 1 and raw['intentional_restarts'][0]['signal'] == 'SIGKILL'
        combined = '\n'.join(logs)
        assert combined.count('Could not acknowledge cross-server protocol packet:') >= 3
        assert combined.count('SGPROTOCOL outbox retransmit | scheduled true') == 3
        assert combined.count('Could not read cross-server protocol outbox:') >= 3
        total_snapshots += len(decoded['snapshots'])
        total_packets += len(decoded['packets'])
        checks += len(raw['checks'])
    assert len(summary['runtime']) == 2
    return dict(consistent=True, manifest_files=len(manifest), runtime_checks=checks,
                independently_decoded_snapshots=total_snapshots, independently_decoded_packets=total_packets,
                hmac_rechecked_portably=False,
                scope='Portable SHA-256, bounded binary decoding, original packet identity/lifetime, fault logs, '
                      'single delivery and cleared-inbox replay. The separate local HMAC checks used excluded test keys. '
                      'No human, physical power-loss or performance acceptance.')


if __name__ == '__main__':
    print(json.dumps(audit(sys.argv[1]), indent=2))
