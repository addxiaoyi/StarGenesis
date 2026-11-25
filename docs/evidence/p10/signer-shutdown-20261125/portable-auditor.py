"""Portable audit of retained signer shutdown observations, test logs and source hashes."""
from pathlib import Path
import hashlib, json, re, sys

def sha(value):
    return hashlib.sha256(value).hexdigest()

def counts(log):
    return {key: int(re.search(r'^# ' + key + r' (\d+)\s*$', log, re.M)[1])
            for key in ['tests', 'pass', 'fail', 'skipped', 'cancelled']}

def audit(summary_path):
    assert __debug__, 'Run without Python optimization'
    summary_path = Path(summary_path)
    root = summary_path.with_suffix('')
    summary = json.loads(summary_path.read_text())
    manifest = json.loads((root / 'manifest.json').read_text())
    assert manifest == summary['files']
    for name, digest in manifest.items():
        path = root / name
        assert path.resolve().is_relative_to(root.resolve()) and not path.is_symlink()
        assert sha(path.read_bytes()) == digest, name
    assert {str(p.relative_to(root)) for p in root.rglob('*') if p.is_file()} == set(manifest) | {'manifest.json'}
    for label in ['before', 'after']:
        log = (root / f'{label}-probe.log').read_text()
        assert counts(log) == {'tests': 1, 'pass': 1, 'fail': 0, 'skipped': 0, 'cancelled': 0}
        rows = [json.loads(line[2:]) for line in log.splitlines() if line.startswith('# {"shutdownProbe":')]
        assert rows == [json.loads((root / f'{label}-probe.json').read_text())]
        observations = rows[0]['shutdownProbe']
        assert [r['kind'] for r in observations] == ['idle-tls', 'partial-headers', 'partial-body']
        for row in observations:
            assert row['closedBeforeClientCleanup'] == (label == 'after') and row['auditRecords'] == 0
            assert row['lockStillExists'] == (label == 'before')
            if label == 'before':
                assert row['observedMs'] >= 1_900
        expected_probe = (root / 'before-source/organization_signer.test.mjs').read_bytes() + (root / 'shutdown-probe.test-fragment.mjs').read_bytes()
        assert (root / f'{label}-source/probe.test.mjs').read_bytes() == expected_probe
    for name in ['organization_signer.mjs', 'design_exchange.mjs', 'arena_review_sign.mjs']:
        assert (root / 'after-source' / name).read_bytes() == (root / 'source/scripts' / name).read_bytes()
    verification = json.loads((root / 'verification.json').read_text())
    assert verification['lifecycle'] == 'completed' and verification['passed']
    assert {r['jdk'] for r in verification['runs']} == {21, 25}
    for run in verification['runs']:
        logpath = root / f"java{run['jdk']}-signing.log"
        log = logpath.read_text()
        assert sha(logpath.read_bytes()) == run['log_sha256'] and run['exit_code'] == 0
        assert counts(log) == run['counts'] == {'tests': 67, 'pass': 67, 'fail': 0, 'skipped': 0, 'cancelled': 0}
        diagnostics = [json.loads(line[2:]) for line in log.splitlines() if line.startswith('# {')]
        incomplete = [r for r in diagnostics if 'incompleteShutdown' in r]
        signal = [r for r in diagnostics if r.get('signalShutdown')]
        drained = [r for r in diagnostics if r.get('shutdownDrainedSignature')]
        assert {r['incompleteShutdown'] for r in incomplete} == {'tcp', 'idle-tls', 'partial-headers', 'partial-body'}
        assert all(r['lockReleased'] and r['auditRecords'] == 0 for r in incomplete)
        assert len(signal) == 1 and signal[0]['exitCode'] == 0 and signal[0]['incompleteTransports'] == 4
        assert signal[0]['lockReleased'] and signal[0]['processPid'] in summary['observed_owned_processes_exited']
        assert drained == [{'shutdownDrainedSignature': True, 'queuedRefused': 2,
                            'incompleteBodyClosed': True, 'durableRecords': 1, 'exactRestartReplay': True}]
        assert '"invalidMiddleSignatureRejected":true' in log and '"replayedSequences":[1,2048,4096]' in log
        memory = [json.loads(line[2:]) for line in log.splitlines() if line.startswith('# [{"mode":')]
        assert len(memory) == 1 and [r['mode'] for r in memory[0]] == ['commit', 'reload']
        assert all(r['count'] == 512 and r['heapUsed'] < 32 * 1024 * 1024 and r['capacityAndConflictVerified'] for r in memory[0])
    freeze = json.loads((root / 'source-freeze.json').read_text())
    assert freeze['source_sha256'] == summary['source_sha256'] == verification['source_sha256']
    for name, digest in freeze['source_sha256'].items():
        assert sha((root / 'source' / name).read_bytes()) == digest
    reused = json.loads((root / 'java-build-reuse.json').read_text())
    assert reused['unchanged_tracked_module_files'] == 307 and reused['tests_per_jdk'] == 740
    for run in verification['runs']:
        assert run['validator_sha256'] == reused['jars'][str(run['jdk'])]
    assert counts((root / 'targeted.log').read_text()) == {'tests': 6, 'pass': 6, 'fail': 0, 'skipped': 0, 'cancelled': 0}
    assert counts((root / 'reused-node-tests.log').read_text()) == {'tests': 50, 'pass': 50, 'fail': 0, 'skipped': 0, 'cancelled': 0}
    return {'consistent': True, 'manifest_files': len(manifest), 'new_tests': 6, 'targeted_checks': 6,
            'jdk_signing_checks': [67, 67], 'baseline_waiting_transports': 3,
            'fixed_closed_without_client_cleanup': 3,
            'scope': 'Local TCP and synthetic mTLS clients, actual Java validation and SIGTERM. '
                     'Verifies retained observations and exact-retry assertions, not independently decoded receipts. '
                     'No total shutdown-time guarantee, adverse response-backpressure benchmark, production identity, '
                     'machine power-loss or Minecraft performance acceptance.'}

if __name__ == '__main__':
    print(json.dumps(audit(sys.argv[1]), indent=2))
