"""Portable verification of directory-identity probes, signed receipts and ownership regressions."""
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
    faults = ['directory-link', 'replacement-directory', 'relaxed-permissions']
    for label, mode in [('before', 'baseline'), ('after', 'fixed')]:
        report = json.loads((root / f'{label}.json').read_text())
        assert report['mode'] == mode and report['temporaryFixturesRemoved']
        assert [r['fault'] for r in report['scenarios']] == faults
        for row in report['scenarios']:
            fault = row['fault']
            path = root / label / f'{fault}-first.receipt'
            first, proof = verify_receipt(path)
            proofs[str(path.relative_to(root))] = proof
            assert chain([first]) == row['firstHead'] and row['recoveredKnownReceipts']
            assert row['retainedOriginalIndex']
            first_name = sha((first['payload']['client'] + '\n' + first['payload']['requestId']).encode()) + '.receipt'
            assert row['beforeFiles'] == ([] if fault == 'replacement-directory' else [first_name])
            if mode == 'fixed':
                assert not row['publishedNewFile'] and not row['commitReturned'] and not row['replayReturned']
                assert row['count'] == 1 and row['head'] == row['firstHead'] and row['unavailable']
                assert row['changedFiles'] == row['beforeFiles']
            else:
                path = root / label / f'{fault}-next.receipt'
                next_record, proof = verify_receipt(path)
                proofs[str(path.relative_to(root))] = proof
                head = chain([first, next_record])
                next_name = sha((next_record['payload']['client'] + '\n' + next_record['payload']['requestId']).encode()) + '.receipt'
                assert sorted(row['changedFiles']) == sorted(row['beforeFiles'] + [next_name])
                assert next_record['payload']['result'] == first['payload']['result']
                assert row['publishedNewFile']
                assert row['commitReturned'] == (fault != 'directory-link')
                assert row['replayReturned'] == (fault != 'replacement-directory')
                assert row['count'] == (1 if fault == 'directory-link' else 2)
                assert row['head'] == (row['firstHead'] if fault == 'directory-link' else head)
                if fault == 'directory-link':
                    assert row['commitError'] == 'AUDIT_COMMIT_FAILED' and row['unavailable']
    assert len(proofs) == 9
    return {'receipts_verified': 9, 'distinct_signed_artifacts': len({p['artifact_sha256'] for p in proofs.values()}),
            'baseline_incorrect_writes': 3, 'fixed_refusals_without_writes': 3, 'receipt_proofs': proofs}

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
    report = probes(root)
    assert report == json.loads((root / 'independent-probes.json').read_text())
    baseline = json.loads((root / 'baseline-mtls.json').read_text())
    baseline_log = (root / 'baseline-mtls.log').read_text()
    assert baseline['expected_failures'] and baseline['exit_code'] == 1
    assert sha((root / 'baseline-mtls.log').read_bytes()) == baseline['log_sha256']
    assert counts(baseline_log) == {'tests': 2, 'pass': 0, 'fail': 2, 'skipped': 0, 'cancelled': 0}
    assert 'not ok 1 - a copied-replacement audit directory' in baseline_log
    assert 'not ok 2 - a changed signing lock' in baseline_log
    assert baseline_log.count('+   status: 200') == 2
    verification = json.loads((root / 'verification.json').read_text())
    assert verification['lifecycle'] == 'completed' and verification['passed']
    assert {r['jdk'] for r in verification['runs']} == {21, 25}
    for run in verification['runs']:
        logpath = root / f"java{run['jdk']}-signing.log"
        log = logpath.read_text()
        assert sha(logpath.read_bytes()) == run['log_sha256'] and run['exit_code'] == 0
        assert counts(log) == run['counts'] == {'tests': 61, 'pass': 61, 'fail': 0, 'skipped': 0, 'cancelled': 0}
        diagnostics = [json.loads(line[2:]) for line in log.splitlines() if line.startswith('# {')]
        directory = [r for r in diagnostics if 'auditDirectoryFault' in r]
        lock = [r for r in diagnostics if 'auditLockFault' in r]
        delayed = [r for r in diagnostics if 'validationOwnershipFault' in r]
        shutdown = [r for r in diagnostics if r.get('auditDirectoryShutdown')]
        assert {r['auditDirectoryFault'] for r in directory} == {'readable-link', 'dangling-link', 'file', 'missing',
            'empty-replacement', 'copied-replacement', 'relaxed-permissions', 'unreadable'}
        assert {r['auditLockFault'] for r in lock} == {'absent', 'readable-link', 'dangling-link', 'directory', 'changed', 'unreadable'}
        assert {r['validationOwnershipFault'] for r in delayed} == {'directory', 'lock'}
        assert all(r['filesUnchanged'] and r['exactRetryRecovered'] and r['nextSequence'] == 2 for r in directory)
        assert all(r['originalReceiptUnchanged'] and r['exactRetryRecovered'] and r['nextSequence'] == 2 for r in lock)
        assert all(r['originalHeadRetained'] and r['nextSequence'] == 2 for r in delayed)
        assert len(shutdown) == 1 and shutdown[0]['exitCode'] == 1
        assert shutdown[0]['originalFilesPreserved'] and shutdown[0]['exactRetryRecovered']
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
    assert counts((root / 'targeted.log').read_text()) == {'tests': 18, 'pass': 18, 'fail': 0, 'skipped': 0, 'cancelled': 0}
    assert counts((root / 'reused-node-tests.log').read_text()) == {'tests': 50, 'pass': 50, 'fail': 0, 'skipped': 0, 'cancelled': 0}
    return {'consistent': True, 'manifest_files': len(manifest), 'new_tests': 17, 'targeted_checks': 18,
            'jdk_signing_checks': [61, 61], 'raw_probe_receipts_verified': 9, 'distinct_signed_artifacts': 6,
            'baseline_expected_mtls_failures': 2,
            'scope': 'Process-local audit directory device/inode and exact owned-lock checks; real local mTLS '
                     'with synthetic credentials. Does not prove hostile concurrent filesystem-race isolation, '
                     'ancestor directory protection, real organization identity, physical power loss or P11 performance.'}

if __name__ == '__main__':
    print(json.dumps(audit(sys.argv[1]), indent=2))
