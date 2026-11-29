#!/usr/bin/env python3
"""Independent binary/HMAC/request binding and archived build audit; no plugin code is loaded."""
import base64
import hashlib
import hmac
import json
import struct
import sys
import tarfile
import uuid
import xml.etree.ElementTree as ET
from pathlib import Path
from factory_review import factory, Reader
from review_arena import checkpoint, state_hash, offline_uuid, POSITIONS

ROOT = Path(sys.argv[1]).resolve()
SHA = lambda data: hashlib.sha256(data).hexdigest()


def packet(encoded, key):
    assert 64 <= len(encoded) <= 8192
    body, signature = encoded[:-32], encoded[-32:]
    assert hmac.compare_digest(signature, hmac.digest(key, body, 'sha256'))
    offset = 0
    def take(size):
        nonlocal offset
        assert 0 <= size <= len(body) - offset
        value = body[offset:offset+size]; offset += size
        return value
    def number(fmt): return struct.unpack(fmt, take(struct.calcsize(fmt)))[0]
    def text(): return take(number('>H')).decode('utf-8', errors='strict')
    magic, version, kind = number('>I'), number('>I'), number('>B')
    assert magic in (0x53474643, 0x53474143)
    factory = magic == 0x53474643
    assert version in ((1, 2) if factory else (1, 2, 3, 4))
    assert kind in ((0, 1) if factory else (0, 1, 2))
    bound = version == (2 if factory else 4)
    if bound: assert kind == 1
    mode = number('>B') if not factory and bound else version
    assert factory or mode in (1, 2, 3)
    source, target = text(), text()
    authority = text() if not factory and mode >= 2 else ''
    request_id, actor = str(uuid.UUID(bytes=take(16))), str(uuid.UUID(bytes=take(16)))
    times = [number('>q'), number('>q')] if not factory else []
    digest = None; args = None; response = None
    if kind == 0:
        args = [text() for _ in range(number('>B'))]
        assert 1 <= len(args) <= 8
        assert all(1 <= len(a.encode('utf-8')) <= 512 for a in args)
        assert sum(len(a.encode('utf-8')) for a in args) <= 2048
    else:
        if bound: digest = take(32).hex()
        response = text(); assert 1 <= len(response.encode('utf-8')) <= 4096
    assert offset == len(body)
    return dict(factory=factory, version=version, kind=kind, mode=mode, source=source, target=target,
                authority=authority, id=request_id, actor=actor, times=times, digest=digest, args=args,
                response=response, body_sha256=SHA(body))


def audit_probes():
    all_records = {}
    for label in ['baseline', 'java21', 'java25']:
        records = {}
        for line in (ROOT/(label+'-wire-probe.log')).read_text().splitlines():
            if not line or not line[0].isdigit(): continue
            fields = line.split('\t'); case, kind = fields[:2]
            record = records.setdefault(case, [])
            if kind == 'rejected': record.append(dict(kind=kind)); continue
            raw = base64.b64decode(fields[2], validate=True)
            decoded = packet(raw, bytes(32)); decoded['raw_sha256'] = SHA(raw)
            decoded['roundtrip'] = fields[3] == 'true'; record.append(decoded)
        assert len(records) == 56
        accepted = sum(items[0]['kind'] == 0 for items in records.values())
        assert accepted == (40 if label == 'baseline' else 32)
        for case, items in records.items():
            if items[0]['kind'] == 'rejected': continue
            assert len(items) == 3
            request = items[0]
            if label != 'baseline':
                assert all(item['roundtrip'] for item in items)
                for response in items[1:]:
                    assert response['digest'] == request['body_sha256']
                    assert response['id'] == request['id'] and response['actor'] == request['actor']
                    assert (response['source'], response['target']) == (request['target'], request['source'])
                    assert response['authority'] == request['authority'] and response['times'] == request['times']
            elif int(case.split('-')[1]) in (11, 12):
                assert not request['roundtrip'] and request['args'] == ['x?y']
        all_records[label] = records
    assert all_records['java21'] == all_records['java25']
    for case, items in all_records['java21'].items():
        if items[0]['kind'] != 'rejected':
            assert items[0] == all_records['baseline'][case][0]
    return dict(cases_per_artifact=56, accepted_baseline=40, accepted_current=32,
                current_responses_independently_bound=128, unchanged_valid_requests=32,
                lossy_inputs_rejected=8, java21_java25_equal=True)


def audit_builds():
    results = {}
    for label in ['java21', 'java25']:
        info = json.loads((ROOT/label/'build.json').read_text())
        counts = dict(tests=0, failures=0, errors=0, skipped=0, suites=0)
        with tarfile.open(ROOT/label/'reports.tar.gz') as archive:
            for member in archive.getmembers():
                if '/TEST-' not in member.name or not member.name.endswith('.xml'): continue
                suite = ET.fromstring(archive.extractfile(member).read()); counts['suites'] += 1
                for key in ['tests', 'failures', 'errors', 'skipped']: counts[key] += int(suite.get(key, 0))
        assert counts == info['junit'] == dict(tests=1564, failures=0, errors=0, skipped=0, suites=151)
        assert info['plugin_sha256'] == json.loads((ROOT/'artifacts.json').read_text())[label]
        results[label] = info
    return results


def audit_sources():
    frozen = json.loads((ROOT/'source-hashes.json').read_text())
    with tarfile.open(ROOT/'source.tar.gz') as archive:
        contents = {member.name: SHA(archive.extractfile(member).read())
                    for member in archive.getmembers() if member.isfile()}
    assert contents == frozen and len(frozen) == 422
    failures = 0
    for path in (ROOT/'baseline-reproduction').glob('TEST-*.xml'):
        suite = ET.parse(path).getroot()
        assert [int(suite.get(k)) for k in ['tests','failures','errors','skipped']] == [1,0,1,0]
        case = suite.find('testcase')
        assert case.get('name') == 'responseForAnotherCommandCannotRemovePendingRequestWithSameIdentity'
        assert case.find('error').get('type') == 'java.nio.file.NoSuchFileException'
        failures += 1
    assert failures == 2
    return dict(frozen_files=len(frozen), baseline_reproductions=failures)


def audit_server_logs(label, result):
    directory = ROOT/(label+'-runtime')
    for server in [*result['servers'].values(), *result['intentional_restarts']]:
        assert SHA((directory/server['log_file']).read_bytes()) == server['log_sha256']
        if server in result['intentional_restarts']:
            assert (server['exit_code'], server['signal']) in [(0, None), (None, 'SIGKILL')]
        else: assert (server['exit_code'], server['signal']) == (0, None)


def audit_runtime(label, require_pass):
    result = json.loads((ROOT/(label+'-runtime.json')).read_text())
    artifact = ROOT/('baseline.jar' if not require_pass else 'java21/plugin.jar')
    if artifact.exists(): assert result['plugin_jar_sha256'] == SHA(artifact.read_bytes())
    else:
        assert result['plugin_jar_sha256'] == json.loads((ROOT/'artifacts.json').read_text())['baseline' if not require_pass else 'java21']
    assert result.get('error') is None, (label, result.get('error'))
    assert result['passed'] == require_pass
    audit_server_logs(label, result)
    assert all(server['exit_code'] == 0 and server['signal'] is None for server in result['servers'].values())
    checks = result['checks']
    assert len(checks) == (19 if label.endswith('factory') else 40 if label == 'folia-arena' else 34)
    if require_pass: assert all(checks.values())
    else:
        failed = {name for name, passed in checks.items() if not passed}
        assert failed == {'peer_response_binding_legacy-success', 'peer_response_binding_legacy-rejection',
                          'peer_response_binding_actual_bound_response_observed'}, failed
    evidence = result['peer_response_binding']; key = base64.b64decode(evidence['fixture_hmac_key_base64'])
    source_logs = '\n'.join(path.read_text() for path in (ROOT/(label+'-runtime')).glob('hub_a-*.log'))
    request = packet(base64.b64decode(evidence['request_base64']), key)
    assert request['body_sha256'] == evidence['request_digest']
    assert request['id'] == evidence['id'] and request['actor'] == evidence['actor']
    assert request['args'] == (['status'] if evidence['domain'] == 'factory' else ['rooms'])
    assert (request['source'], request['target']) == ('hub_a', 'hub_b')
    assert len(evidence['cases']) == 4
    responses = 0
    for case in evidence['cases']:
        assert 'SGPEER PACKET '+case['response_base64'] in source_logs
        response = packet(base64.b64decode(case['response_base64']), key)
        assert response['id'] == request['id'] and response['actor'] == request['actor']
        assert (response['source'], response['target']) == (request['target'], request['source'])
        assert response['authority'] == request['authority'] and response['times'] == request['times']
        if case['label'].startswith('wrong-'):
            assert response['digest'] != request['body_sha256'] and response['digest'] is not None
        else: assert response['digest'] is None
        assert case['retained'] == (require_pass or case['label'].startswith('wrong-'))
        if require_pass: assert case['messages'] == []
    for encoded in evidence['wire_responses']:
        assert 'SGPEER PACKET '+encoded in source_logs
        response = packet(base64.b64decode(encoded), key); assert response['id'] == request['id']
        if response['digest'] == request['body_sha256']:
            assert response['actor'] == request['actor'] and response['kind'] == 1
            assert (response['source'], response['target']) == (request['target'], request['source'])
            assert response['authority'] == request['authority'] and response['times'] == request['times']
            responses += 1
            expected = response['response'] if evidence['domain'] == 'factory' else '远程竞技结果 | '+response['response']
            assert expected == evidence['final_message']
    assert (responses > 0) == require_pass
    snapshot_data = []
    for name in ['before', 'after']:
        snapshot = evidence[name]
        raw = (ROOT/(label+'-runtime')/snapshot['file']).read_bytes()
        assert SHA(raw) == snapshot['sha256']
        if evidence['domain'] == 'factory':
            decoded = factory(raw)
            assert decoded['tick'] == 3 and decoded['jobs'] == 0
        else:
            decoded = checkpoint(raw)
            assert decoded['tick'] == 0 and decoded['revision'] == 0 and not decoded['started']
            assert not decoded['seats'] and not decoded['pending']
            assert decoded['positions'] == POSITIONS and decoded['points'] == {'blue': 0, 'red': 0}
            assert decoded['stateHash'] == state_hash(0, POSITIONS, decoded['reference'])
        snapshot_data.append(raw)
    assert snapshot_data[0] == snapshot_data[1]
    return dict(checks=len(checks), failed=[k for k,v in checks.items() if not v],
                matched_responses=responses, snapshots=2, seconds=result['duration_seconds'],
                server_exits={k:v['exit_code'] for k,v in result['servers'].items()},
                restarts=len(result.get('intentional_restarts', [])))


def audit_cluster():
    label = 'paper-cluster'
    cluster = json.loads((ROOT/(label+'-runtime.json')).read_text())
    assert cluster['passed'] and not cluster.get('error') and all(cluster['checks'].values())
    assert len(cluster['checks']) == 21
    assert cluster['plugin_jar_sha256'] == json.loads((ROOT/'artifacts.json').read_text())['java21']
    audit_server_logs(label, cluster)
    cleanup = cluster['cluster_cleanup']
    assert cleanup['process_exit_code'] == 0 and len(cleanup['closed']) == 3
    for member in cleanup['closed']:
        assert member['exit_code'] == -15
        assert SHA((ROOT/(label+'-runtime-etcd')/Path(member['log']).name).read_bytes()) == member['sha256']
    expected = {'pending': (0, 6, {'red:2': 2}), 'successor': (0, 6, {'red:2': 2}),
                'completed-round': (1, 9, {}), 'ambiguous-commit': (1, 10, {'red:1': 0}),
                'rerouted-retry': (1, 10, {'red:1': 0}), 'duplicate-replay': (1, 10, {'red:1': 0}),
                'before-crash': (1, 10, {'red:1': 0}), 'after-crash': (1, 10, {'red:1': 0})}
    assert set(cluster['cluster_checkpoints']) == set(expected)
    players = [offline_uuid(n) for n in ['SgRelaySource','SgRelayTarget','SgClusterBlue','SgClusterPeer']]
    snapshots = {}
    for name, item in cluster['cluster_checkpoints'].items():
        raw = (ROOT/(label+'-runtime')/item['file']).read_bytes()
        assert len(raw) == item['bytes'] and SHA(raw) == item['sha256']
        assert hashlib.sha256(raw[:-32]).digest() == raw[-32:]
        data = Reader(raw[:-32])
        assert (data.number('>i'), data.number('>i')) == (0x53474152, 1)
        room = checkpoint(data.take(data.count(32768)))
        assert data.number('>i') == 1
        design = json.loads(data.text(limit=262144)); data.end()
        digest = design['metadata'].pop('hash')
        assert SHA(json.dumps(design, ensure_ascii=False, sort_keys=True, separators=(',', ':')).encode()) == digest
        assert room['reference'] == [design['metadata']['id']['value'], design['metadata']['version'], digest]
        assert (room['tick'], room['revision'], room['pending']) == expected[name]
        assert room['id'] == cluster['arena_room_id'] and room['host'] == players[0] and room['started']
        assert room['seats'] == dict(zip(['red:1','red:2','blue:1','blue:2'], players))
        positions = dict(POSITIONS)
        if room['tick']: positions['red:2'] = [1, 1]
        assert room['positions'] == positions and room['points'] == {'blue': 0, 'red': 0}
        assert room['stateHash'] == state_hash(room['tick'], positions, room['reference'])
        snapshots[name] = raw
    assert snapshots['pending'] == snapshots['successor']
    assert len({snapshots[name] for name in list(expected)[3:]}) == 1
    request = base64.b64decode(cluster['uncertain_request']['original_packet'], validate=True)
    assert SHA(request) == cluster['uncertain_request']['packet_sha256']
    # This cluster fixture did not export its ephemeral key; verify structure, not HMAC.
    data = Reader(request[:-32])
    assert [data.number('>i'), data.number('>i'), data.number('>B')] == [0x53474143, 3, 0]
    assert [data.text('>H') for _ in range(3)] == ['hub_a','hub_b','runtime_test']
    data.identity(); assert data.identity() == players[0]
    created, expires = data.number('>q'), data.number('>q'); assert expires - created == 30000
    assert data.number('>B') == 4
    assert [data.text('>H') for _ in range(4)] == ['act',cluster['arena_room_id'],'1','wait']
    data.end()
    return dict(checks=len(cluster['checks']), snapshots=len(snapshots), state_and_design_hashes=True,
                byte_identical_takeover_and_retries=True, passed=True, shutdown_confirmed=True,
                cluster_request_hmac_reverified=False)


report = dict(wire=audit_probes(), builds=audit_builds(), sources=audit_sources())
if '--wire-only' not in sys.argv:
    labels=['baseline-factory','baseline-arena','paper-factory','folia-factory','paper-arena','folia-arena']
    report['runtime'] = {label:audit_runtime(label, not label.startswith('baseline')) for label in labels}
    factory_snapshots = [(ROOT/(label+'-runtime')/'peer-binding-snapshots/after.checkpoint').read_bytes()
                         for label in ['baseline-factory','paper-factory','folia-factory']]
    assert factory_snapshots[0] == factory_snapshots[1] == factory_snapshots[2]
    report['cluster'] = audit_cluster()
manifest = ROOT/'manifest.json'
if manifest.exists():
    entries = json.loads(manifest.read_text())
    for name, expected in entries.items(): assert SHA((ROOT/name).read_bytes()) == expected, name
    report['manifest_files'] = len(entries)
    scripts = json.loads((ROOT/'script-hashes.json').read_text())
    with tarfile.open(ROOT/'scripts.tar.gz') as archive:
        archived_scripts = {member.name: SHA(archive.extractfile(member).read())
                            for member in archive.getmembers() if member.isfile()}
    assert archived_scripts == scripts
    for path in ROOT.glob('*-runtime.json'):
        result = json.loads(path.read_text())
        assert result['benchmark_script_sha256'] == scripts['scripts/protocol_proxy_smoke.mjs']
        if 'arena_scenario_sha256' in result:
            name = 'arena_cluster_runtime.mjs' if 'cluster' in result else 'arena_proxy_smoke_scenario.mjs'
            assert result['arena_scenario_sha256'] == scripts['scripts/'+name]
    for name, item in json.loads((ROOT/'runtime-files.json').read_text()).items():
        data = (ROOT/name).read_bytes()
        assert len(data) == item['bytes'] and SHA(data) == item['sha256']
    processes = json.loads((ROOT/'processes.json').read_text())
    assert all(row['exited'] for row in processes)
    report['recorded_processes_exited'] = len(processes)
report['passed'] = True
print(json.dumps(report, indent=2, ensure_ascii=False))
