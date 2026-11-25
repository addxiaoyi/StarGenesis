"""Portable audit of retained validator lifecycle observations and regression evidence."""
from pathlib import Path
import hashlib, json, re, sys

def sha(value):
    return hashlib.sha256(value).hexdigest()

def counts(log):
    return {key: int(re.search(r'^# ' + key + r' (\d+)\s*$', log, re.M)[1])
            for key in ['tests', 'pass', 'fail', 'skipped', 'cancelled']}

def passed(log, n):
    assert counts(log) == {'tests': n, 'pass': n, 'fail': 0, 'skipped': 0, 'cancelled': 0}

def event_index(events, event, pid):
    return next(i for i, row in enumerate(events) if row['event'] == event and row['pid'] == pid)

def check_diagnostics(log, summary):
    rows = [json.loads(line[2:]) for line in log.splitlines() if line.startswith('# {')]
    failures = [r for r in rows if 'validatorFailure' in r]
    assert [(r['validatorFailure'], r['stage']) for r in failures] == [
        ('stdout', 'canonicalize'), ('stderr', 'canonicalize'), ('combined', 'canonicalize'),
        ('stdout', 'verify'), ('timeout', 'canonicalize'), ('exit', 'canonicalize'), ('signal', 'canonicalize')]
    for row in failures:
        fault, pid, events = row['validatorFailure'], row['failedPid'], row['events']
        start, closed = event_index(events, 'spawn', pid), event_index(events, 'close', pid)
        following = next(i for i, r in enumerate(events) if i > start and r['event'] == 'spawn')
        assert start < event_index(events, 'exit', pid) < closed < following
        assert closed < event_index(events, 'response', pid)
        killed = fault not in ['exit', 'signal']
        assert [r for r in events if r['event'] == 'kill' and r['pid'] == pid] == (
            [{'event': 'kill', 'pid': pid, 'signal': 'SIGKILL'}] if killed else [])
        assert row['error'] == ('VALIDATOR_TIMEOUT' if fault == 'timeout' else
                                'VALIDATOR_OUTPUT_LIMIT' if killed else 'DESIGN_VALIDATION_FAILED')
        assert row['failedRequestAbsentBeforeRetry'] and row['durableRecords'] == 2 and row['exactRestartReplay']
        spawned = [r['pid'] for r in events if r['event'] == 'spawn']
        assert len(spawned) == (6 if row['stage'] == 'verify' else 5)
        for child in spawned:
            assert child in summary['observed_owned_processes_exited']
            assert event_index(events, 'spawn', child) < event_index(events, 'exit', child) < event_index(events, 'close', child)
    launch = [r for r in rows if r.get('validatorLaunchFailure')]
    assert launch == [{'validatorLaunchFailure': True, 'failedRecords': 0, 'exactRestartReplay': True}]
    shutdown = [r for r in rows if r.get('validatorFailureShutdown')]
    assert len(shutdown) == 1
    row = shutdown[0]
    assert row['failedRecords'] == 0 and row['lockReleasedAfterChildClose'] and row['restartRecovered']
    assert event_index(row['events'], 'close', row['failedPid']) < event_index(row['events'], 'service-close', row['failedPid'])
    duration = re.search(r'^ok \d+ - validator timeout failure[^\n]+\n  ---\n  duration_ms: ([0-9.]+)', log, re.M)
    assert duration and float(duration[1]) >= 30_000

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
        passed(log, 1)
        rows = [json.loads(line[2:]) for line in log.splitlines() if line.startswith('# {"validatorLifecycleProbe":')]
        assert rows == [json.loads((root / f'{label}-probe.json').read_text())]
        assert [r['stream'] for r in rows[0]['validatorLifecycleProbe']] == ['stdout', 'stderr']
        for row in rows[0]['validatorLifecycleProbe']:
            events, pid, next_pid = row['events'], row['failedPid'], row['nextPid']
            assert row['nextStartedBeforeFailedExit'] == row['nextStartedBeforeFailedClose'] == (label == 'before')
            assert (event_index(events, 'spawn', next_pid) < event_index(events, 'exit', pid)) == (label == 'before')
            assert (event_index(events, 'spawn', next_pid) < event_index(events, 'close', pid)) == (label == 'before')
            assert row['rejectedStatus'] == 422 and row['queuedStatus'] == 200 and row['durableRecords'] == 1 and row['lockReleased']
        expected = (root / 'before-source/organization_signer.test.mjs').read_bytes() + (root / 'validator-lifecycle-probe.test-fragment.mjs').read_bytes()
        assert (root / f'{label}-source/probe.test.mjs').read_bytes() == expected
    baseline = (root / 'baseline-regressions.log').read_text()
    assert counts(baseline) == {'tests': 4, 'pass': 0, 'fail': 4, 'skipped': 0, 'cancelled': 0}
    failed = [json.loads(line.removeprefix("  error: '").removesuffix("'"))
              for line in baseline.splitlines() if line.startswith("  error: '[{\"event\":")]
    assert len(failed) == 4
    for events in failed:
        pid = next(r['pid'] for r in events if r['event'] == 'kill')
        start = event_index(events, 'spawn', pid)
        following = next(i for i, r in enumerate(events) if i > start and r['event'] == 'spawn')
        assert following < event_index(events, 'close', pid)
    for name in ['organization_signer.mjs', 'design_exchange.mjs', 'arena_review_sign.mjs']:
        assert (root / 'after-source' / name).read_bytes() == (root / 'source/scripts' / name).read_bytes()
    freeze = json.loads((root / 'source-freeze.json').read_text())
    earlier_test = (root / freeze['targeted_test_source']).read_text()
    assert sha(earlier_test.encode()) == freeze['targeted_source_sha256']
    launch_header = "test('validator launch failure leaves no receipt and recovers the same request after executable repair',"
    assert earlier_test.replace(launch_header + ' async t => {',
        launch_header + "\n  { skip: process.platform === 'win32' }, async t => {") == (root / 'source/scripts/organization_signer.test.mjs').read_text()
    verification = json.loads((root / 'verification.json').read_text())
    assert verification['lifecycle'] == 'completed' and verification['passed']
    assert {r['jdk'] for r in verification['runs']} == {21, 25}
    for run in verification['runs']:
        logpath = root / f"java{run['jdk']}-signing.log"
        log = logpath.read_text()
        assert sha(logpath.read_bytes()) == run['log_sha256'] and run['exit_code'] == 0
        passed(log, 76)
        assert counts(log) == run['counts']
        check_diagnostics(log, summary)
        assert '"invalidMiddleSignatureRejected":true' in log and '"replayedSequences":[1,2048,4096]' in log
        memory = [json.loads(line[2:]) for line in log.splitlines() if line.startswith('# [{"mode":')]
        assert len(memory) == 1 and [r['mode'] for r in memory[0]] == ['commit', 'reload']
        assert all(r['count'] == 512 and r['heapUsed'] < 32 * 1024 * 1024 and r['capacityAndConflictVerified'] for r in memory[0])
    assert freeze['source_sha256'] == summary['source_sha256'] == verification['source_sha256']
    for name, digest in freeze['source_sha256'].items():
        assert sha((root / 'source' / name).read_bytes()) == digest
    reused = json.loads((root / 'java-build-reuse.json').read_text())
    assert reused['unchanged_tracked_module_files'] == 307 and reused['tests_per_jdk'] == 740
    for run in verification['runs']:
        assert run['validator_sha256'] == reused['jars'][str(run['jdk'])]
        build = json.loads((root / f"reused-java{run['jdk']}-build.json").read_text())
        assert build['jdk'] == run['jdk'] and build['counts'] == {'tests': 740, 'failures': 0, 'errors': 0, 'skipped': 0}
    targeted = (root / 'targeted.log').read_text()
    passed(targeted, 9); check_diagnostics(targeted, summary)
    passed((root / 'reused-node-tests.log').read_text(), 50)
    node = json.loads((root / 'node-reuse.json').read_text())
    assert node['passed'] == 50 and sha((root / 'reused-node-tests.log').read_bytes()) == node['log_sha256']
    for name, digest in node['files'].items():
        assert freeze['source_sha256'][name] == digest
    return {'consistent': True, 'manifest_files': len(manifest), 'new_tests': 9, 'targeted_checks': 9,
            'jdk_signing_checks': [76, 76], 'expected_baseline_failures': 4,
            'before_after_probe_cases': 2, 'real_timeout_per_test_seconds': 30,
            'scope': 'Real local subprocess exit/close events, controlled validator faults, actual Java recovery and synthetic mTLS. '
                     'Retained lifecycle observations and retry assertions; no independent receipt decoding, '
                     'OS reaping deadline, production identity, machine power-loss or Minecraft performance acceptance.'}

if __name__ == '__main__':
    print(json.dumps(audit(sys.argv[1]), indent=2))
