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

ROOT = Path(sys.argv[1]).resolve()
SHA = lambda data: hashlib.sha256(data).hexdigest()


def packet(encoded, key):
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
        results[label] = info
    return results


def audit_runtime(label, require_pass):
    result = json.loads((ROOT/(label+'-runtime.json')).read_text())
    artifact = ROOT/('baseline.jar' if not require_pass else 'java21/plugin.jar')
    if artifact.exists(): assert result['plugin_jar_sha256'] == SHA(artifact.read_bytes())
    else:
        assert result['plugin_jar_sha256'] == json.loads((ROOT/'artifacts.json').read_text())['baseline' if not require_pass else 'java21']
    assert result.get('error') is None, (label, result.get('error'))
    assert result['passed'] == require_pass
    assert all(server['exit_code'] == 0 and server['signal'] is None for server in result['servers'].values())
    checks = result['checks']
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
    responses = 0
    for case in evidence['cases']:
        response = packet(base64.b64decode(case['response_base64']), key)
        assert response['id'] == request['id'] and response['actor'] == request['actor']
        if case['label'].startswith('wrong-'):
            assert response['digest'] != request['body_sha256'] and response['digest'] is not None
        else: assert response['digest'] is None
        assert case['retained'] == (require_pass or case['label'].startswith('wrong-'))
        if require_pass: assert case['messages'] == []
    for encoded in evidence['wire_responses']:
        assert 'SGPEER PACKET '+encoded in source_logs
        response = packet(base64.b64decode(encoded), key); assert response['id'] == request['id']
        if response['digest'] == request['body_sha256']:
            responses += 1
            expected = response['response'] if evidence['domain'] == 'factory' else '远程竞技结果 | '+response['response']
            assert expected == evidence['final_message']
    assert (responses > 0) == require_pass
    snapshot_data = []
    for name in ['before', 'after']:
        snapshot = evidence[name]
        raw = (ROOT/(label+'-runtime')/snapshot['file']).read_bytes()
        assert SHA(raw) == snapshot['sha256']
        assert hashlib.sha256(raw[:-32]).digest() == raw[-32:]
        snapshot_data.append(raw)
    assert snapshot_data[0] == snapshot_data[1]
    return dict(checks=len(checks), failed=[k for k,v in checks.items() if not v],
                matched_responses=responses, snapshots=2, seconds=result['duration_seconds'],
                server_exits={k:v['exit_code'] for k,v in result['servers'].items()},
                restarts=len(result.get('intentional_restarts', [])))


report = dict(wire=audit_probes(), builds=audit_builds())
if '--wire-only' not in sys.argv:
    labels=['baseline-factory','baseline-arena','paper-factory','folia-factory','paper-arena','folia-arena']
    report['runtime'] = {label:audit_runtime(label, not label.startswith('baseline')) for label in labels}
    factory_snapshots = [(ROOT/(label+'-runtime')/'peer-binding-snapshots/after.checkpoint').read_bytes()
                         for label in ['baseline-factory','paper-factory','folia-factory']]
    assert factory_snapshots[0] == factory_snapshots[1] == factory_snapshots[2]
    cluster = json.loads((ROOT/'paper-cluster-runtime.json').read_text())
    assert cluster['passed'] and not cluster.get('error') and all(cluster['checks'].values())
    assert all(run['exit_code'] == 0 for run in cluster['servers'].values())
    assert cluster['cluster_cleanup']['process_exit_code'] == 0 and len(cluster['cluster_cleanup']['closed']) == 3
    report['cluster'] = dict(checks=len(cluster['checks']), passed=True, shutdown_confirmed=True)
manifest = ROOT/'manifest.json'
if manifest.exists():
    entries = json.loads(manifest.read_text())
    for name, expected in entries.items(): assert SHA((ROOT/name).read_bytes()) == expected, name
    report['manifest_files'] = len(entries)
report['passed'] = True
print(json.dumps(report, indent=2, ensure_ascii=False))
