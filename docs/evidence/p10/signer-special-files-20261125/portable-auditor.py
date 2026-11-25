"""Portable source, timeout, mTLS regression and artifact evidence checks; no service is started."""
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
    labels = ['bounded-file-read', 'signer-configuration', 'offline-audit-receipt']
    for name, mode in [('before', 'baseline'), ('after', 'fixed')]:
        probe = json.loads((root / f'{name}.json').read_text())
        assert probe['mode'] == mode and probe['temporary_fixtures_removed']
        assert [r['scenario'] for r in probe['scenarios']] == labels
        for row in probe['scenarios']:
            assert row['owned_process_exited'] and row['stdout'] == '' and row['timeout_seconds'] == 2
            if mode == 'baseline':
                assert row['timed_out'] and row['exit_code'] == -9 and row['stderr'] == ''
                assert row['elapsed_seconds'] >= row['timeout_seconds']
            else:
                assert not row['timed_out'] and row['exit_code'] == 1 and 'regular file' in row['stderr']
        for script in ['design_exchange.mjs', 'arena_review_sign.mjs', 'organization_signer.mjs']:
            source = root / ('before-source' if mode == 'baseline' else 'source/scripts') / script
            assert sha(source.read_bytes()) == probe['source_sha256'][script]
    verification = json.loads((root / 'verification.json').read_text())
    assert verification['lifecycle'] == 'completed' and verification['passed']
    assert [r['name'] for r in verification['runs']] == ['node', 'java21-signing', 'java25-signing']
    subprocess_pids = []
    for row in verification['runs']:
        logpath = root / (row['name'] + '.log')
        log = logpath.read_text()
        assert sha(logpath.read_bytes()) == row['log_sha256'] and row['exit_code'] == 0
        expected = 50 if row['name'] == 'node' else 44
        assert counts(log) == row['counts'] == {'tests': expected, 'pass': expected, 'fail': 0, 'skipped': 0, 'cancelled': 0}
        if expected == 50:
            assert re.search(r'ok \d+ - a named pipe without a writer is rejected', log)
            continue
        diagnostics = [json.loads(line[2:]) for line in log.splitlines() if line.startswith('# {"namedPipe')]
        assert len(diagnostics) == 4
        startup = diagnostics[0]
        assert startup == {'namedPipeStartupInputs': ['configuration', 'tls-key', 'tls-certificate',
                          'client-ca', 'author-key', 'validator'], 'allRejectedWithoutTimeout': True}
        for fault, diagnostic in zip(['receipt', 'validator'], diagnostics[1:3]):
            assert diagnostic['namedPipeFault'] == fault and diagnostic['rejectedStatus'] == 503
            assert diagnostic['keysStatusDuringFault'] == 200 and diagnostic['exactRetryRecovered']
            assert diagnostic['nextSequence'] == 2 and diagnostic['exitCode'] == 0
            subprocess_pids.append(diagnostic['processPid'])
        lock = diagnostics[3]
        assert lock['namedPipeFault'] == 'lock' and lock['exitCode'] == 1
        assert lock['originalLockPreserved'] and lock['explicitOwnedRecovery']
        subprocess_pids.extend([lock['processPid'], lock['recoveryProcessPid']])
        for name in ['a failed commit cannot forget', 'reload refuses a shorter-prefix', 'reload refuses a valid-divergent-chain']:
            assert re.search(r'ok \d+ - ' + re.escape(name), log)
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
    for row in verification['runs'][1:]:
        assert row['validator_sha256'] == reused['jars'][str(row['jdk'])]
    assert counts((root / 'targeted.log').read_text()) == {'tests': 6, 'pass': 6, 'fail': 0, 'skipped': 0, 'cancelled': 0}
    assert set(subprocess_pids) <= set(summary['observed_owned_processes_exited'])
    return {'consistent': True, 'manifest_files': len(manifest), 'baseline_timeouts': 3,
            'fixed_immediate_rejections': 3, 'new_tests': 5, 'node_checks': 50, 'jdk_signing_checks': [44, 44],
            'scope': 'Linux FIFO files without writers, synthetic provisioned inputs and real local mTLS. '
                     'Portable audit checks retained source hashes, process observations and regression logs; '
                     'it does not repeat requests or independently decode signature receipts. No Windows FIFO, '
                     'general filesystem latency, real organization, physical power-loss or Minecraft performance acceptance.'}

if __name__ == '__main__':
    print(json.dumps(audit(sys.argv[1]), indent=2))
