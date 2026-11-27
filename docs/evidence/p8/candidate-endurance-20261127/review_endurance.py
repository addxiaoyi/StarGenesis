"""Independently verify this fixed WAIT fixture's state hashes and probe transcripts.

No Java codec, running service, private key or network access is used. This is
specific to the archived three-design fixture; it is not a general arena replay.
"""
from collections import Counter
from pathlib import Path
import base64
import copy
import hashlib
import json
import sys
import uuid

sys.dont_write_bytecode = True
from review_arena import checkpoint, state_hash, POSITIONS


def require(condition, message):
    if not condition:
        raise ValueError(message)


def sha(data):
    return hashlib.sha256(data).hexdigest()


def designs(directory):
    documents = {}
    for path in directory.rglob('*.json'):
        value = json.loads(path.read_bytes())
        unhashed = copy.deepcopy(value)
        digest = unhashed['metadata'].pop('hash')
        require(sha(json.dumps(unhashed, ensure_ascii=False, sort_keys=True,
                               separators=(',', ':')).encode()) == digest, 'Invalid design hash')
        metadata = value['metadata']
        identity = metadata['id']['value']
        require(identity not in documents, 'Duplicate design')
        require(path.parent.name == sha(identity.encode()) and
                path.name == metadata['version'] + '-' + digest + '.json', 'Design path mismatch')
        documents[identity] = value
    require(set(documents) == {'cluster:leaf', 'cluster:middle', 'cluster:root'}, 'Missing fixture designs')
    for name, dependency in [('leaf', None), ('middle', 'leaf'), ('root', 'middle')]:
        value = documents['cluster:' + name]
        meta = value['metadata']
        expected = [] if dependency is None else [dict(id=dict(value='cluster:' + dependency),
                    version='1.0.0', hash=documents['cluster:' + dependency]['metadata']['hash'])]
        require(meta['dependencies'] == expected and meta['schemaVersion'] == 2 and
                meta['version'] == '1.0.0' and meta['source'] == 'cluster:fixture' and
                meta['author'] == str(uuid.UUID(int=1)), 'Fixture metadata mismatch')
        require((value['width'], value['height'], value['durationSteps'], value['unitBudget']) ==
                (16, 16, 1200, 4), 'Fixture dimensions mismatch')
        require(value['layout'] == dict(obstacles=[dict(x=6, y=6), dict(x=9, y=9)],
                objectives=[dict(x=8, y=7), dict(x=7, y=8)],
                teams=[dict(id='red', spawns=[dict(x=0, y=0), dict(x=0, y=1)]),
                       dict(id='blue', spawns=[dict(x=15, y=15), dict(x=15, y=14)])]), 'Fixture layout mismatch')
        require(value['victory'] == dict(combination='ALL', conditions=[
                dict(metric='CONTROLLED_OBJECTIVES', threshold=1),
                dict(metric='OBJECTIVE_POINTS', threshold=3)]), 'Fixture victory mismatch')
    return ['cluster:root', '1.0.0', documents['cluster:root']['metadata']['hash']]


class Trace:
    def __init__(self, path, process):
        self.path, self.process, self.index = path, process, 0
        lines = path.read_text().splitlines()
        require(lines.pop(0) == 'READY' and len(lines) % 2 == 0, 'Incomplete probe trace: ' + str(path))
        self.records = []
        for index in range(0, len(lines), 2):
            command, response = lines[index:index + 2]
            require(command.startswith('> ') and
                    (response == 'OK' or response.startswith(('OK ', 'ERROR '))), 'Malformed probe record')
            self.records.append((command[2:], response))

    def take(self, command, response=None):
        require(self.index < len(self.records), 'Missing command: ' + command)
        actual, observed = self.records[self.index]
        require(actual == command, f'{self.path.name} record {self.index}: expected {command}, got {actual}')
        self.index += 1
        if response is not None:
            require(observed == response, f'{command}: response mismatch {observed}')
        return observed

    def owner(self, expected, previous, count):
        while True:
            response = self.take('POLL')
            if response == f'OK {expected}|true|{count}':
                return
            require(response in [f'OK {previous}|false|0', f'OK {previous}|false|1',
                                 'OK |false|0', 'OK |false|1'], 'Unexpected ownership poll: ' + response)

    def end(self):
        require(self.index == len(self.records), 'Unconsumed probe records: ' + str(self.path))


def review(root):
    require(__debug__, 'Run without Python optimization')
    root = Path(root)
    result = json.loads((root / 'result.json').read_text())
    require(result['lifecycle'] == 'completed' and result['passed'] is True and
            result['rounds_requested'] == len(result['rounds']) == 120 and
            result['room_deleted'] is True and result.get('current_round') is None, 'Incomplete 120-round run')
    reference = designs(root / 'runtime/process-0/hub_a-published')
    seats = {slot: str(uuid.UUID(int=index)) for index, slot in
             enumerate(['red:1', 'red:2', 'blue:1', 'blue:2'], 1)}
    room, actors = result['room_id'], list(seats.values())
    decoded, unique = [], set()

    def inspect(encoded, tick, revision, pending):
        raw = base64.b64decode(encoded, validate=True)
        state = checkpoint(raw)
        require(state['id'] == room and state['host'] == actors[0] and state['started'] and
                state['reference'] == reference and state['seats'] == seats, 'Checkpoint identity mismatch')
        require(state['tick'] == tick and state['revision'] == revision and
                state['pending'] == pending, 'Checkpoint turn mismatch')
        require(state['positions'] == POSITIONS and state['points'] == {'blue': 0, 'red': 0},
                'WAIT replay changed positions or scores')
        require(state['stateHash'] == state_hash(tick, POSITIONS, reference), 'Simulation state hash mismatch')
        unique.add(sha(raw))
        decoded.append(state)
        return state

    inspect(result['baseline_checkpoint'], 0, 5, {})
    for index, record in enumerate(result['rounds']):
        lost = record['fault'] == 'lost_commit_response_then_partition'
        pending = {'red:1': 0, 'red:2': 0} if lost else {'red:1': 0}
        inspect(record['pending_checkpoint'], index, 5 + 4 * index + len(pending), pending)
        state = inspect(record['completed_checkpoint'], index + 1, 5 + 4 * (index + 1), {})
        require(state['file_sha256'] == record['checkpoint_sha256'], 'Checkpoint file hash mismatch')
    checkpoint_count = len(decoded)
    require(len(unique) == checkpoint_count == 241, 'Missing unique checkpoints')

    paths = sorted((root / 'runtime').glob('process-*'), key=lambda path: int(path.name.split('-')[1]))
    require([path.name for path in paths] == [f'process-{n}' for n in range(14)] and
            len(result['probes']) == 14, 'Incomplete probe lifecycles')
    traces = []
    for directory, process in zip(paths, result['probes']):
        logs = list(directory.glob('*.probe.log'))
        require(len(logs) == 1, 'Ambiguous probe log')
        traces.append(Trace(logs[0], process))
    require([t.path.name for t in traces[:2]] == ['hub_a.probe.log', 'hub_b.probe.log'], 'Initial roles mismatch')
    active, standby = traces[:2]
    active.owner('hub_a', '', 0)
    active.take('SEED', 'OK')
    active.take(f'CREATE {room} {actors[0]}', 'OK')
    for slot, actor in seats.items():
        active.take(f'JOIN {room} {actor} {slot}', 'OK')
    active.take(f'START {room} {actors[0]}', 'OK')

    def snapshot(trace, expected):
        response = trace.take('SNAPSHOT ' + room)
        require(response == 'OK ' + expected, 'Transcript and result checkpoint mismatch')

    snapshot(active, result['baseline_checkpoint'])
    next_process, guard_failures, lost_errors = 2, 0, 0
    for index, record in enumerate(result['rounds']):
        old, new = record['old_owner'], record['new_owner']
        require(active.path.name == old + '.probe.log' and standby.path.name == new + '.probe.log',
                'Role and process mismatch')
        active.take(f'ACT {room} {actors[0]} {index} WAIT', 'OK')
        submitted = 1
        if record['fault'] == 'lost_commit_response_then_partition':
            active.take(f'ACT {room} {actors[1]} {index} WAIT',
                        'ERROR IOException etcd request did not complete within its bounded deadline')
            submitted, lost_errors = 2, lost_errors + 1
        crash = record['fault'] == 'owned_probe_crash'
        if crash:
            require(active.process['pid'] == record['crashed_pid'] and
                    active.process['exit_code'] == -9, 'Crash process mismatch')
            active.end()
        else:
            require(active.take('GUARD') in ['ERROR IOException etcd returned HTTP 503',
                    'ERROR IOException Arena cluster ownership is unavailable'], 'Partition guard was not rejected')
            guard_failures += 1
        standby.owner(new, old, 1)
        snapshot(standby, record['pending_checkpoint'])
        if crash:
            active = traces[next_process]
            next_process += 1
            require(active.path.name == old + '.probe.log', 'Replacement probe role mismatch')
        # A fresh replacement has not owned/reloaded rooms yet; an existing former owner retains one.
        active.take('POLL', f'OK {new}|false|{0 if crash else 1}')
        active.take('GUARD', 'ERROR IOException Arena cluster ownership is unavailable')
        guard_failures += 1
        active, standby = standby, active
        for actor in actors[submitted:]:
            active.take(f'ACT {room} {actor} {index} WAIT', 'OK')
        snapshot(active, record['completed_checkpoint'])
    active.take('DELETE ' + room, 'OK')
    for trace in [active, standby]:
        require(trace.process['exit_code'] == 0, 'Unexpected surviving probe exit')
        trace.take('CLOSE', 'OK')
        trace.end()
    require(next_process == 14, 'Missing replacement processes')
    counts = Counter(command.split()[0] for trace in traces for command, _ in trace.records)
    require(counts['ACT'] == 480 and counts['SNAPSHOT'] == 241 and
            counts['GUARD'] == guard_failures == 228 and lost_errors == 36, 'Transcript totals mismatch')
    return dict(consistent=True, rounds=120, result_checkpoints=checkpoint_count,
                transcript_snapshots=counts['SNAPSHOT'], unique_checkpoints=241,
                simulation_state_hashes_recomputed=checkpoint_count, design_hashes_recomputed=3,
                successful_wait_submissions=480 - lost_errors, uncertain_response_wait_submissions=lost_errors,
                rejected_guards=guard_failures, probe_lifecycles=14, owned_probe_crashes=12,
                commands=dict(sorted(counts.items())), final_tick=120, final_revision=485,
                scope='Independent fixed-map WAIT replay, design and state hashes, exact transcript/result binding, '
                      'ownership transitions and process accounting. Successful DELETE is in the probe transcript; '
                      'the authoritative etcd absence check remains a runtime-harness observation. '
                      'No HTTP packet capture, human, physical power-loss or performance acceptance.')


if __name__ == '__main__':
    print(json.dumps(review(sys.argv[1]), indent=2))
