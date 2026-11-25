#!/usr/bin/env python3
"""Repeated real-etcd lease takeovers with pending turns and independent checkpoint inspection."""
import argparse
import base64
import hashlib
import io
import json
import os
from pathlib import Path
import signal
import struct
import subprocess
import time
import uuid
import xml.etree.ElementTree as ET

from arena_cluster_faults import Cluster, Probe, sha, wait_owner


def checkpoint(encoded):
    assert 128 <= len(encoded) <= 32768
    assert hashlib.sha256(encoded[:-32]).digest() == encoded[-32:]
    stream = io.BytesIO(encoded[:-32])

    def number(format):
        length = struct.calcsize(format)
        value = stream.read(length)
        assert len(value) == length
        return struct.unpack(format, value)[0]

    def text():
        length = number('>H')
        assert length <= 512
        value = stream.read(length)
        assert len(value) == length
        return value.decode('utf-8')  # This fixture deliberately uses ASCII identifiers only.

    assert number('>i') == 2
    identity = str(uuid.UUID(bytes=stream.read(16)))
    host = str(uuid.UUID(bytes=stream.read(16)))
    reference = [text(), text(), stream.read(32).hex()]
    assert number('>B') == 1
    count = number('>B'); assert count <= 64
    seats = {text(): str(uuid.UUID(bytes=stream.read(16))) for _ in range(count)}
    count = number('>B'); assert count <= 64
    pending = {text(): number('>B') for _ in range(count)}
    tick = number('>q')
    state_hash = stream.read(32).hex()
    count = number('>B'); assert count <= 64
    positions = {text(): [number('>i'), number('>i')] for _ in range(count)}
    count = number('>B'); assert count <= 8
    scores = {text(): number('>q') for _ in range(count)}
    revision = number('>q')
    assert stream.read() == b''
    return {'id': identity, 'host': host, 'reference': reference, 'seats': seats, 'pending': pending,
            'tick': tick, 'state_hash': state_hash, 'positions': positions, 'scores': scores, 'revision': revision}


def room_checkpoint(blob):
    assert hashlib.sha256(blob[:-32]).digest() == blob[-32:]
    assert struct.unpack('>ii', blob[:8]) == (0x53474152, 1)
    size = struct.unpack('>i', blob[8:12])[0]
    assert 128 <= size <= 32768
    return blob[12:12 + size]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ('etcd', 'java', 'plugin-jar', 'directory', 'result'):
        parser.add_argument('--' + name, required=True)
    parser.add_argument('--rounds', type=int, default=60)
    args = parser.parse_args()
    assert 1 <= args.rounds <= 120, 'Bounded endurance run requires 1..120 rounds'
    directory, result_path = Path(args.directory).resolve(), Path(args.result).resolve()
    assert not directory.exists() and not result_path.exists(), 'Use fresh paths'
    directory.mkdir(parents=True)
    result = {'lifecycle': 'running', 'passed': False, 'worker_pid': os.getpid(), 'rounds_requested': args.rounds,
              'rounds': [], 'started_at': time.time(), 'plugin_sha256': sha(args.plugin_jar),
              'script_sha256': sha(__file__), 'harness_sha256': sha(Path(__file__).with_name('arena_cluster_faults.py')),
              'fixture_sha256': sha('scripts/fixtures/ArenaClusterProbe.java'),
              'scope': 'Shared local host, three mutual-TLS etcd members and two production store processes. '
              'Repeated partitions, lost commit responses and owned probe JVM crashes. Not a Minecraft, human, '
              'machine power-loss, geographic network or isolated-performance acceptance.'}
    result_path.parent.mkdir(parents=True, exist_ok=True)

    def save():
        temporary = result_path.with_suffix('.tmp')
        temporary.write_text(json.dumps(result, indent=2) + '\n')
        temporary.replace(result_path)

    cluster, probes = None, []
    previous_handlers = {}

    def interrupted(signum, _frame):
        result['interrupted_by'] = signal.Signals(signum).name
        raise InterruptedError('Endurance worker received ' + result['interrupted_by'])

    save()
    try:
        for signum in (signal.SIGTERM, signal.SIGINT):
            previous_handlers[signum] = signal.signal(signum, interrupted)
        report = next(Path('stargenesis-paper/target/surefire-reports').glob('TEST-*.xml'))
        properties = {item.attrib['name']: item.attrib['value'] for item in ET.parse(report).findall('.//property')}
        dependencies = [path for path in properties['java.class.path'].split(os.pathsep) if path.endswith('.jar')]
        classes = directory / 'classes'; classes.mkdir()
        classpath = os.pathsep.join([str(Path(args.plugin_jar).resolve()), str(classes), *dependencies])
        subprocess.run([str(Path(args.java).with_name('javac')), '-proc:none', '-cp', classpath, '-d', str(classes),
                        'scripts/fixtures/ArenaClusterProbe.java'], check=True)
        cluster = Cluster(args.etcd, directory / 'etcd', tls=True)
        result['cluster'] = cluster.metadata()

        def new_probe(name):
            location = directory / ('process-' + str(len(probes))); location.mkdir()
            probe = Probe(args.java, classpath, name, cluster, location)
            probes.append(probe)
            result['owned_probe_pids'] = [item.child.pid for item in probes]
            return probe

        active = new_probe('hub_a')
        standby = new_probe('hub_b')
        wait_owner(active, active.name)
        active.command('SEED')
        room = str(uuid.uuid4())
        actors = [str(uuid.UUID(int=index)) for index in range(1, 5)]
        key = '/stargenesis/arena/fault_test/rooms/' + room
        result['room_id'] = room
        active.command(f'CREATE {room} {actors[0]}')
        for actor, slot in zip(actors, ['red:1', 'red:2', 'blue:1', 'blue:2']):
            active.command(f'JOIN {room} {actor} {slot}')
        active.command(f'START {room} {actors[0]}')
        result['baseline_checkpoint'] = active.command('SNAPSHOT ' + room)
        baseline = checkpoint(base64.b64decode(result['baseline_checkpoint']))
        for index in range(args.rounds):
            old_name = active.name
            record = {'index': index, 'started_at': time.time(), 'old_owner': active.name, 'new_owner': standby.name}
            result['current_round'] = record
            save()
            active.command(f'ACT {room} {actors[0]} {index} WAIT')
            submitted = 1
            crash = index % 10 == 9
            if index % 3 == 2 and not crash:
                cluster.control({'action': 'drop-room-response', 'server': active.name})
                active.command(f'ACT {room} {actors[1]} {index} WAIT', error=True)
                submitted = 2
                record['fault'] = 'lost_commit_response_then_partition'
            else:
                record['fault'] = 'owned_probe_crash' if crash else 'partition'
            committed = cluster.get(key)
            frozen = room_checkpoint(committed)
            before = checkpoint(frozen)
            record['pending_checkpoint'] = base64.b64encode(frozen).decode('ascii')
            assert before['tick'] == index and before['revision'] == 5 + index * 4 + submitted
            assert len(before['pending']) == submitted
            if crash:
                active.child.kill(); active.child.wait(timeout=10)
                record['crashed_pid'] = active.child.pid
            else:
                cluster.control({'action': 'partition', 'server': active.name})
                active.command('GUARD', error=True)
            save()
            wait_owner(standby, standby.name)
            record['takeover_seconds'] = time.time() - record['started_at']
            assert base64.b64decode(standby.command('SNAPSHOT ' + room)) == frozen
            assert cluster.get(key) == committed
            if crash:
                active = new_probe(old_name)
            else:
                cluster.control({'action': 'heal', 'server': active.name})
            assert active.command('POLL').startswith(standby.name + '|false|')
            active.command('GUARD', error=True)
            assert cluster.get(key) == committed
            active, standby = standby, active
            for actor in actors[submitted:]:
                active.command(f'ACT {room} {actor} {index} WAIT')
            completed = room_checkpoint(cluster.get(key))
            after = checkpoint(completed)
            assert after['tick'] == index + 1 and after['revision'] == 5 + (index + 1) * 4 and not after['pending']
            for field in ('id', 'host', 'reference', 'seats', 'positions', 'scores'):
                assert after[field] == baseline[field], field
            assert base64.b64decode(active.command('SNAPSHOT ' + room)) == completed
            record.update({'passed': True, 'tick': after['tick'], 'revision': after['revision'],
                           'completed_checkpoint': base64.b64encode(completed).decode('ascii'),
                           'checkpoint_sha256': hashlib.sha256(completed).hexdigest(), 'finished_at': time.time()})
            result['rounds'].append(record)
            result['current_round'] = None
            save()
        active.command('DELETE ' + room)
        assert cluster.get(key) is None
        result['room_deleted'] = True
        result['passed'] = True
        result['lifecycle'] = 'completed'
    except BaseException as failure:
        import traceback
        result['error'] = ''.join(traceback.format_exception(failure))
        result['lifecycle'] = 'failed'
    finally:
        # A second termination request must not interrupt owned-process cleanup and lose the result.
        for signum in previous_handlers:
            signal.signal(signum, signal.SIG_IGN)
        result['probes'] = []
        for probe in probes:
            try: result['probes'].append(probe.close())
            except Exception as failure:
                if probe.child.poll() is None: probe.child.kill(); probe.child.wait(timeout=5)
                result['probes'].append({'pid': probe.child.pid, 'exit_code': probe.child.returncode, 'error': str(failure)})
                result['passed'] = False
        if cluster:
            result['faults'] = cluster.history
            try:
                result['members'] = cluster.close()
            except Exception as failure:
                result['cleanup_error'] = repr(failure)
                result['passed'] = False
        if not result['passed']:
            result['lifecycle'] = 'failed'
        result['finished_at'] = time.time()
        save()
        for signum, handler in previous_handlers.items():
            signal.signal(signum, handler)
        print(json.dumps({'passed': result['passed'], 'rounds': len(result['rounds']), 'error': result.get('error')}))
    return 0 if result['passed'] else 1


if __name__ == '__main__':
    raise SystemExit(main())
