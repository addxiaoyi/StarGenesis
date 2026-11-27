import base64
import copy
import hashlib
import struct
import unittest
import uuid

from audit_arena_endurance import audit


PLUGIN = 'a' * 64
ROOM = str(uuid.UUID(int=99))
SEATS = [('red:1', 1), ('red:2', 2), ('blue:1', 3), ('blue:2', 4)]


def encoded_checkpoint(tick, revision, pending=(), displaced=False):
    """Independent, small binary fixture writer; no production Java encoder is used."""
    def text(value):
        raw = value.encode('ascii')
        return struct.pack('>H', len(raw)) + raw

    raw = struct.pack('>i', 2) + uuid.UUID(ROOM).bytes + uuid.UUID(int=1).bytes
    raw += text('genesis:arena_ruleset') + text('1.1.0') + bytes.fromhex('b' * 64)
    raw += bytes([1, 4])
    for slot, identity in SEATS:
        raw += text(slot) + uuid.UUID(int=identity).bytes
    raw += bytes([len(pending)])
    for slot in pending:
        raw += text(slot) + bytes([0])
    raw += struct.pack('>q', tick) + hashlib.sha256(f'state-{tick}'.encode()).digest() + bytes([4])
    for slot, identity in SEATS:
        raw += text(slot) + struct.pack('>ii', identity + int(displaced), identity)
    raw += bytes([2]) + text('red') + struct.pack('>q', 0) + text('blue') + struct.pack('>q', 0)
    raw += struct.pack('>q', revision)
    raw += hashlib.sha256(raw).digest()
    return base64.b64encode(raw).decode()


def passing_result():
    result = {'plugin_sha256': PLUGIN, 'lifecycle': 'completed', 'passed': True,
              'current_round': None, 'room_deleted': True, 'room_id': ROOM,
              'rounds_requested': 60, 'started_at': 1, 'finished_at': 1502,
              'baseline_checkpoint': encoded_checkpoint(0, 5), 'rounds': [], 'faults': [],
              'cluster': {'members': [{'pid': p} for p in (20, 21, 22)], 'tls_directory': 'test-only',
                          'endpoints': {'hub_a': 'https://127.0.0.1:10001', 'hub_b': 'https://127.0.0.1:10002'}},
              'members': [{'pid': p, 'exit_code': -15} for p in (20, 21, 22)], 'probes': []}
    owners = {'hub_a': 1, 'hub_b': 2}
    for index in range(60):
        old, new = ('hub_a', 'hub_b') if index % 2 == 0 else ('hub_b', 'hub_a')
        crash, lost = index % 10 == 9, index % 3 == 2 and index % 10 != 9
        pending = ('red:1', 'red:2') if lost else ('red:1',)
        completed = encoded_checkpoint(index + 1, 5 + 4 * (index + 1))
        record = {'index': index, 'old_owner': old, 'new_owner': new, 'passed': True,
                  'started_at': 2 + 25 * index, 'finished_at': 24 + 25 * index, 'takeover_seconds': 20,
                  'fault': 'owned_probe_crash' if crash else 'lost_commit_response_then_partition' if lost else 'partition',
                  'pending_checkpoint': encoded_checkpoint(index, 5 + 4 * index + len(pending), pending),
                  'completed_checkpoint': completed, 'tick': index + 1, 'revision': 5 + 4 * (index + 1),
                  'checkpoint_sha256': hashlib.sha256(base64.b64decode(completed)).hexdigest()}
        if crash:
            record['crashed_pid'] = owners[old]
            result['probes'].append({'pid': owners[old], 'exit_code': -9})
            owners[old] = 3 + len(result['probes'])
        else:
            if lost:
                result['faults'].append({'action': 'drop-room-response', 'server': old})
            result['faults'].extend([{'action': 'partition', 'server': old}, {'action': 'heal', 'server': old}])
        result['rounds'].append(record)
    result['probes'].extend({'pid': pid, 'exit_code': 0} for pid in owners.values())
    return result


class EnduranceAuditTest(unittest.TestCase):
    def setUp(self):
        self.result = passing_result()

    def reject(self, result=None):
        with self.assertRaises((ValueError, AssertionError, KeyError)):
            audit(self.result if result is None else result, PLUGIN)

    def test_complete_trace_proves_recorded_turn_continuity_and_all_fault_kinds(self):
        report = audit(self.result, PLUGIN)
        self.assertEqual(report['rounds'], 60)
        self.assertEqual(report['faults'], {'partition': 36, 'lost_commit_response_then_partition': 18, 'owned_probe_crash': 6})
        self.assertEqual((report['final_tick'], report['final_revision']), (60, 245))
        self.assertEqual(report['owned_process_exit_records'], 11)
        self.result['members'][0]['exit_code'] = 0
        self.assertTrue(audit(self.result, PLUGIN)['consistent'])

    def test_running_failed_or_truncated_runs_cannot_pass(self):
        for key, value in [('lifecycle', 'running'), ('passed', False), ('current_round', {'index': 60}),
                           ('room_deleted', False), ('rounds_requested', 61)]:
            with self.subTest(key=key):
                modified = copy.deepcopy(self.result); modified[key] = value; self.reject(modified)
        self.result['rounds'].pop()
        self.result['rounds_requested'] = 59
        self.reject()

    def test_a_different_build_cannot_inherit_the_result(self):
        self.result['plugin_sha256'] = 'b' * 64
        self.reject()

    def test_corrupt_checkpoint_and_hash_substitution_are_rejected(self):
        for field in ['pending_checkpoint', 'completed_checkpoint']:
            with self.subTest(field=field):
                modified = copy.deepcopy(self.result)
                raw = bytearray(base64.b64decode(modified['rounds'][5][field])); raw[100] ^= 1
                modified['rounds'][5][field] = base64.b64encode(raw).decode()
                self.reject(modified)
        self.result['rounds'][5]['checkpoint_sha256'] = '0' * 64
        self.reject()

    def test_validly_encoded_but_lost_pending_input_is_rejected(self):
        self.result['rounds'][2]['pending_checkpoint'] = encoded_checkpoint(2, 15, ('red:1',))
        self.reject()

    def test_validly_encoded_extra_turn_wrong_revision_or_movement_is_rejected(self):
        for tick, revision, displaced in [(2, 9, False), (1, 10, False), (1, 9, True)]:
            with self.subTest(tick=tick, revision=revision, displaced=displaced):
                modified = copy.deepcopy(self.result)
                value = encoded_checkpoint(tick, revision, displaced=displaced)
                modified['rounds'][0].update(completed_checkpoint=value,
                    checkpoint_sha256=hashlib.sha256(base64.b64decode(value)).hexdigest())
                self.reject(modified)

    def test_ownership_and_injected_faults_must_follow_the_recorded_schedule(self):
        for key, value in [('old_owner', 'hub_b'), ('new_owner', 'hub_a'), ('fault', 'partition'), ('index', 3)]:
            with self.subTest(key=key):
                modified = copy.deepcopy(self.result); modified['rounds'][2][key] = value; self.reject(modified)
        self.result['faults'].pop()
        self.reject()

    def test_missing_cleanup_and_unexpected_process_death_are_rejected(self):
        for field in ['probes', 'members']:
            with self.subTest(field=field):
                modified = copy.deepcopy(self.result); modified[field].pop(); self.reject(modified)
                modified = copy.deepcopy(self.result); modified[field][-1]['exit_code'] = -9; self.reject(modified)
        self.result['cleanup_error'] = 'cleanup timed out'
        self.reject()

    def test_time_coverage_cannot_hide_a_discontinuity(self):
        for key, value in [('started_at', 0), ('finished_at', 5000), ('takeover_seconds', -1)]:
            with self.subTest(key=key):
                modified = copy.deepcopy(self.result); modified['rounds'][2][key] = value; self.reject(modified)

    def test_a_plaintext_cluster_does_not_prove_mutual_tls(self):
        self.result['cluster']['endpoints']['hub_a'] = 'http://127.0.0.1:10001'
        self.reject()


if __name__ == '__main__':
    unittest.main()
