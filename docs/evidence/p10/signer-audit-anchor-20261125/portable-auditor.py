"""Portable independent verification of process-anchor probes and their signed receipts."""
from pathlib import Path
import base64, hashlib, json, re, struct, sys, uuid
from cryptography.hazmat.primitives.serialization import load_der_public_key
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PublicKey
sys.dont_write_bytecode = True

def sha(value):
    return hashlib.sha256(value).hexdigest()

def canonical(value):
    return json.dumps(value, ensure_ascii=False, separators=(',', ':'), sort_keys=True).encode()

def verify_receipt(path):
    raw = path.read_bytes()
    record = json.loads(raw)
    assert set(record) == {'payload', 'checksum'}
    payload = record['payload']
    assert set(payload) == {'version', 'sequence', 'previous', 'client', 'requestId', 'requestHash',
                            'signedAt', 'configurationSha256', 'result'}
    assert payload['version'] == 1 and payload['sequence'] in [1, 2]
    assert isinstance(payload['signedAt'], int) and payload['signedAt'] > 0
    for key in ['previous', 'client', 'requestHash', 'configurationSha256']:
        assert re.fullmatch('[0-9a-f]{64}', payload[key])
    assert str(uuid.UUID(payload['requestId'])) == payload['requestId']
    assert sha(canonical(payload)) == record['checksum']
    result = payload['result']
    assert set(result) == {'role', 'subject', 'publicKeyBase64', 'keyFingerprint', 'documentHash',
                          'designId', 'kind', 'artifactBase64'}
    artifact = base64.b64decode(result['artifactBase64'], validate=True)
    assert 189 <= len(artifact) <= 262144 + 512 and artifact[:5] == bytes.fromhex('5347443101')
    author = str(uuid.UUID(bytes=artifact[5:21]))
    fingerprint = artifact[21:85].decode('ascii')
    key_size = struct.unpack('>H', artifact[85:87])[0]
    assert 32 <= key_size <= 128
    key = artifact[87:87 + key_size]
    size = struct.unpack('>I', artifact[87 + key_size:91 + key_size])[0]
    document = artifact[91 + key_size:-64]
    assert 2 <= size <= 262144 and len(document) == size
    assert sha(key) == fingerprint == result['keyFingerprint']
    assert key == base64.b64decode(result['publicKeyBase64'], validate=True)
    public = load_der_public_key(key)
    assert isinstance(public, Ed25519PublicKey)
    public.verify(artifact[-64:], f'StarGenesis/DesignSignature/1\n{author}\n{fingerprint}\n{sha(document)}'.encode())
    design = json.loads(document)
    assert canonical(design) == document
    metadata = design['metadata']
    assert author == result['subject'] == metadata['author'] and result['role'] == 'author'
    assert result['designId'] == metadata['id']['value'] and result['kind'] == design['kind'] == 'BLUEPRINT'
    declared = metadata.pop('hash')
    assert sha(canonical(design)) == declared == result['documentHash']
    return record, {'sha256': sha(raw), 'checksum': record['checksum'], 'artifact_sha256': sha(artifact),
                    'signature_verified': True, 'document_hash': declared}

def chain(records):
    previous = '0' * 64
    for number, record in enumerate(records, 1):
        assert record['payload']['sequence'] == number and record['payload']['previous'] == previous
        previous = record['checksum']
    return previous

def probes(root):
    proofs = {}
    for directory in ['before', 'before-v2', 'after']:
        for path in sorted((root / directory).glob('*.receipt')):
            _, proofs[str(path.relative_to(root))] = verify_receipt(path)
    assert len(proofs) == 19
    scenarios = ['failed-commit-empty', 'shorter-prefix', 'valid-divergent-chain']
    for label in ['before-v2', 'after']:
        report = json.loads((root / f'{label}.json').read_text())
        assert report['temporaryFixturesRemoved'] and [r['scenario'] for r in report['scenarios']] == scenarios
        for row in report['scenarios']:
            scenario = row['scenario']
            def read(name):
                return json.loads((root / label / f'{scenario}-{name}.receipt').read_text())
            first = read('first')
            original = [first] if scenario == 'failed-commit-empty' else [first, read('second')]
            assert chain(original) == row['headBefore'] and len(original) == row['countBefore']
            assert row['originalRecoveryVerified']
            if label == 'after':
                assert row['rejected'] and row['unavailable']
                assert row['countBefore'] == row['countAfter'] and row['headBefore'] == row['headAfter']
            else:
                assert not row['rejected'] and not row['unavailable']
                if scenario == 'failed-commit-empty':
                    assert row['countAfter'] == 0 and row['headAfter'] == '0' * 64
                    assert row['conflictingRequestReissued']
                    reissued = read('reissued')
                    assert chain([reissued]) != chain([first])
                    for key in ['client', 'requestId', 'result']:
                        assert reissued['payload'][key] == first['payload'][key]
                    assert reissued['payload']['requestHash'] != first['payload']['requestHash']
                elif scenario == 'shorter-prefix':
                    assert row['countAfter'] == 1 and row['headAfter'] == chain([first])
            if scenario == 'failed-commit-empty':
                assert row['commitError'] == 'AUDIT_COMMIT_FAILED'
            if scenario == 'valid-divergent-chain':
                changed = [read('changed-first'), read('changed-second')]
                alternative_head = chain(changed)
                assert alternative_head != chain(original)
                expected = json.loads(json.dumps(original))
                expected[0]['payload']['signedAt'] += 1
                expected[0]['checksum'] = sha(canonical(expected[0]['payload']))
                expected[1]['payload']['previous'] = expected[0]['checksum']
                expected[1]['checksum'] = sha(canonical(expected[1]['payload']))
                assert expected == changed
                if label == 'before-v2':
                    assert row['headAfter'] == alternative_head and row['countAfter'] == 2
    failure = json.loads((root / 'probe-initial-failure.json').read_text())
    assert not failure['passed'] and (root / 'before.json').read_bytes() == b''
    return {'receipts_verified': len(proofs), 'unique_signed_artifacts': len({r['artifact_sha256'] for r in proofs.values()}),
            'baseline_scenarios_reproduced': 3, 'fixed_scenarios_rejected_and_recovered': 3,
            'receipt_proofs': proofs}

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
    report = probes(root)
    assert report == json.loads((root / 'independent-probes.json').read_text())
    verification = json.loads((root / 'verification.json').read_text())
    assert verification['lifecycle'] == 'completed' and verification['passed']
    assert {run['jdk'] for run in verification['runs']} == {21, 25}
    for run in verification['runs']:
        logpath = root / f"java{run['jdk']}-signing.log"
        assert sha(logpath.read_bytes()) == run['log_sha256'] and run['exit_code'] == 0
        log = logpath.read_text()
        counts = {key: int(re.search(r'^# ' + key + r' (\d+)\s*$', log, re.M)[1])
                  for key in ['tests', 'pass', 'fail', 'skipped', 'cancelled']}
        assert counts == run['counts'] == {'tests': 40, 'pass': 40, 'fail': 0, 'skipped': 0, 'cancelled': 0}
        for name in ['a failed commit cannot forget', 'reload refuses a shorter-prefix',
                     'reload refuses a valid-divergent-chain', 'failure after receipt publication']:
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
    for run in verification['runs']:
        assert run['validator_sha256'] == reused['jars'][str(run['jdk'])]
    assert '# pass 49\n' in (root / 'reused-node-tests.log').read_text()
    assert '# pass 4\n' in (root / 'targeted.log').read_text()
    return {'consistent': True, 'manifest_files': len(manifest),
            'receipts_verified': report['receipts_verified'], 'unique_signed_artifacts': report['unique_signed_artifacts'],
            'jdk_signing_checks': [40, 40], 'new_tests': 3,
            'scope': 'Synthetic mTLS and local production-ledger checks; process-local recovery anchor only. '
                     'A fresh process still needs an independent external head/count to detect rollback. '
                     'No production identity, physical power-loss or Minecraft performance acceptance.'}

if __name__ == '__main__':
    print(json.dumps(audit(sys.argv[1]), indent=2))
