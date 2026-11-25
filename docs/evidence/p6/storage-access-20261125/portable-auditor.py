"""Portable structural review; HMAC authentication itself needs the excluded local test keys."""
import base64
import hashlib
import importlib.util
import json
from pathlib import Path
import sys

sys.dont_write_bytecode = True


def review(summary_path):
    summary_path = Path(summary_path)
    summary = json.loads(summary_path.read_text())
    directory = summary_path.with_suffix('')
    files = summary['files']
    assert json.loads((directory / 'manifest.json').read_text()) == files
    for name, digest in files.items():
        assert hashlib.sha256((directory / name).read_bytes()).hexdigest() == digest, name
    assert summary['implementation_commit'] == 'b9c64ee'
    assert summary['targeted_java_tests'] == 48 and summary['node_tests'] == 49
    for build in summary['builds'].values():
        assert build['counts'] == dict(tests=518, failures=0, errors=0, skipped=0)
        assert build['signing_checks'] == 28 and build['signing_exit_code'] == 0
    before = (directory / 'probe/before-probe.log').read_text().splitlines()
    after = (directory / 'probe/after-probe.log').read_text().splitlines()
    assert before[0] == after[0] == 'permission_fault_effective=true'
    assert sum('FALSE_ABSENT' in line or 'FALSE_EMPTY' in line for line in before) == 6
    assert before[-1] == 'previous_receipt_after_next_write=LOST'
    assert sum('REJECTED:AccessDeniedException' in line for line in after) == 6
    assert after[-1] == 'previous_receipt_after_rejected_reload=PRESERVED'
    spec = importlib.util.spec_from_file_location('factory_review', directory / 'factory-packet-review.py')
    factory = importlib.util.module_from_spec(spec); spec.loader.exec_module(factory)
    checks = 0
    checkpoint_hashes = set()
    for record in summary['runtime']:
        relative = record['mode'] + '-' + record['kind']
        raw = json.loads((directory / relative / 'result.json').read_text())
        assert raw['passed'] and not raw.get('error') and all(raw['checks'].values())
        assert len(raw['checks']) == {'factory': 37, 'arena': 41}[record['mode']]
        checks += len(raw['checks'])
        assert raw['plugin_jar_sha256'] == summary['plugin_sha256']
        assert all(server['exit_code'] == 0 for server in raw['servers'].values())
        for run in list(raw['servers'].values()) + raw['intentional_restarts']:
            assert hashlib.sha256((directory / relative / 'logs' / run['log_file']).read_bytes()).hexdigest() == run['log_sha256']
        assert raw['intentional_restarts'][0]['signal'] == 'SIGKILL'
        if record['mode'] == 'factory':
            assert len(raw['intentional_restarts']) == 3
            for run in raw['intentional_restarts'][1:]:
                assert run['exit_code'] == 0 and run['signal'] is None
                log = (directory / relative / 'logs' / run['log_file']).read_text()
                assert 'Cannot load virtual factory or relay checkpoints' in log and 'StarGenesis ready' not in log
            fault = raw['factory_inaccessible_relay']
            assert fault['mode'] == '0600'
            for name in ['checkpoint', 'receipt', 'transaction', 'organization']:
                assert fault[name + '_before'] == fault[name + '_after']
            assert fault['checkpoint_before'] == raw['prepared_factory_transaction']['before']
            assert fault['transaction_before'] == raw['prepared_factory_transaction']['transaction']
            admission = raw['factory_target_admission']
            packet = base64.b64decode(admission['packet_base64'], validate=True)
            assert hashlib.sha256(packet).hexdigest() == admission['packet_sha256']
            receipts = (directory / relative / 'final-receipts.checkpoint').read_bytes()
            factory.receipt_review(receipts, admission['request_id'], hashlib.sha256(packet[:-32]).hexdigest())
            replay = json.loads((directory / relative / 'exact-replay.json').read_text())
            checkpoint_hash = hashlib.sha256((directory / relative / 'final-factory.checkpoint').read_bytes()).hexdigest()
            assert replay['checkpoint_sha256'] == checkpoint_hash == record['pre_fix_final_checkpoint_sha256']
            assert replay['exact_replay_equal'] and replay['tick'] == 5 and replay['member_components'] == 28
            assert replay['commands'] == 7 and replay['station_jobs'] == 0 and replay['production_actions'] == 2
            checkpoint_hashes.add(checkpoint_hash)
        else:
            assert len(raw['intentional_restarts']) == 1
            assert raw['cluster_cleanup']['process_exit_code'] == 0
            assert len(raw['cluster_cleanup']['closed']) == 3
    assert checks == 156 and len(summary['runtime']) == 4 and len(checkpoint_hashes) == 1
    return {'consistent': True, 'manifest_files': len(files), 'runtime_checks': checks,
            'factory_final_states_identical': True,
            'scope': 'Portable hash, result, startup-refusal log, receipt-body binding and replay-report review. '
                     'Local HMAC keys and the JAR required to repeat the production-session replay are excluded.'}


if __name__ == '__main__':
    print(json.dumps(review(sys.argv[1]), indent=2))
