"""Independently validate local settlement runtime replies and persisted proposals."""
from pathlib import Path
import hashlib
import json
import re
import settlement_review


def review(directory):
    directory = Path(directory)
    raw = json.loads((directory / 'result.json').read_text())
    assert raw['passed'] and raw['lifecycle'] == 'completed' and not raw.get('error') and not raw.get('cleanup_error')
    assert len(raw['checks']) == 34 and all(v is True for v in raw['checks'].values())
    assert hashlib.sha256((directory / 'server.log').read_bytes()).hexdigest() == raw['server_log_sha256']
    config = (directory / 'plugins/StarGenesis/config.yml').read_text()
    assert re.search(r'^  allow-real-settlement: false$', config, re.M)
    log = (directory / 'server.log').read_text()
    assert 'Could not pass event' not in log and 'Unhandled exception executing command' not in log
    lives = raw['lifecycles']
    assert len(lives) == len({r['pid'] for r in lives}) == 4
    assert all(r['ready'] and r['exit_code'] == 0 and r['signal'] is None for r in lives)
    assert sum('StarGenesis ready |' in line and 'real-settlement=disabled' in line for line in log.splitlines()) == 4
    expected_checks = {
        'non_op_denied_before_receipt_query', 'unknown_preserves_journal', 'throw_preserves_journal',
        'authorized_player_reconciles_once', 'player_identity_and_artifact_retained', 'stale_request_does_not_query',
        'reconciled_cursor_is_not_automatically_advanced', 'known_missing_apply_starts_compensation_without_transfers',
        'known_applied_compensation_finishes_abort', 'missing_compensation_remains_pending_without_execution',
        'journal_search_fault_reports_unavailable', 'journal_search_fault_does_not_query_observer',
        'journal_search_fault_preserves_journal_and_audit', 'data_search_fault_reports_unavailable',
        'data_search_fault_does_not_query_observer', 'data_search_fault_preserves_journal_and_audit',
        'cursor_write_failure_retains_old_cursor_and_audit', 'cursor_write_repair_rechecks_and_commits_once',
        'audit_write_failure_does_not_advance', 'audit_repair_retries_successfully', 'inactive_cannot_advance',
        'drift_cannot_advance', 'replace-during-query_cannot_advance', 'withdraw_cannot_advance',
        'withdrawn_service_is_not_reused', 'fresh_registration_can_reconcile', 'corrupt_prior_audit_blocks_reconciliation',
        'no-grant_prevents_observer_invocation', 'wrong-hash_prevents_observer_invocation',
        'restart_restores_reviews_and_can_reconcile', 'old_player_audit_is_unchanged_after_restarts',
        'concurrent_journal_command_is_rejected_without_backlog', 'late_applied_observation_cannot_commit_after_timeout',
        'observer_callbacks_stay_on_global_scheduler'}
    assert set(raw['checks']) == expected_checks
    assert log.count('StarGenesis stopped cleanly;') == 4 and 'StarGenesis shutdown is incomplete' not in log
    threads = [dict(callback=c, global_=g == 'true', thread=t) for c,g,t in re.findall(
        r'SGRECOVERY THREAD callback=(selection|identity|observation) global=(true|false) thread=([^\r\n]+)', log)]
    reported = [dict(callback=r['callback'], global_=r['global'], thread=r['thread']) for r in raw['callback_threads']]
    assert threads == reported and all(r['global_'] for r in threads)
    counts = {name: sum(r['callback'] == name for r in threads) for name in ['selection','identity','observation']}
    assert counts['observation'] == log.count('SGRECOVERY QUERY key=') == 16
    assert counts['selection'] >= counts['observation'] and counts['identity'] > counts['selection']
    expected_thread = r'Server thread' if raw['kind'] == 'paper' else r'Folia Region Scheduler Thread #[0-9]+'
    assert all(re.fullmatch(expected_thread, r['thread']) for r in threads)
    late = raw['timed_out_observation']
    assert late['saga_id'] == settlement_review.ident(7)
    assert late['provider_delay_ms'] == 5500 and late['dispatch_timeout_ms'] == 5000
    assert late['audit_count_before'] == late['audit_count_after'] == 7
    decisions = [settlement_review.decision(p.read_bytes()) for p in (directory/'plugins/StarGenesis/settlement-recovery').glob('*.review')]
    before = next(r['before'] for r in decisions if r['before']['id'] == late['saga_id'])
    assert late['before_sha256'] == late['after_sha256'] == before['sha256']
    assert late['log'] in log and 'Settlement journal is busy; retry after the pending request.' in late['log']
    assert 'Settlement request could not complete; inspect the journal before retrying.' in late['log']
    assert 'Settlement reconciled' not in late['log']
    decoded = settlement_review.review(directory / 'plugins/StarGenesis', raw)
    return {'passed': True, 'checks': 34, 'lifecycles': 4, 'decoded': decoded, 'callback_counts': counts, 'late_observation_discarded': True}


if __name__ == '__main__':
    import sys
    print(json.dumps(review(sys.argv[1]), indent=2))
