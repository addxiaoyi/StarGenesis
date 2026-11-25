"""Independent binary, published path/content and Ed25519 review of storage fixtures.

Requires Python cryptography; never loads a plugin class or launches Minecraft.
Java modified-UTF fields in these fixtures are ASCII (empty reason/fingerprints).
"""
from pathlib import Path
import base64
import hashlib
import json
import struct
import uuid
from cryptography.hazmat.primitives.serialization import load_der_public_key
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PublicKey


def sha(value):
    return hashlib.sha256(value).hexdigest()


class Reader:
    def __init__(self, data): self.data, self.offset = data, 0
    def take(self, length):
        assert length >= 0 and self.offset + length <= len(self.data)
        value = self.data[self.offset:self.offset + length]
        self.offset += length
        return value
    def integer(self): return struct.unpack('>I', self.take(4))[0]
    def short(self): return struct.unpack('>H', self.take(2))[0]
    def long(self): return struct.unpack('>q', self.take(8))[0]
    def identity(self): return str(uuid.UUID(bytes=self.take(16)))
    def text(self): return self.take(self.short()).decode('ascii')
    def end(self): assert self.offset == len(self.data)


def checked(path):
    encoded = Path(path).read_bytes()
    assert len(encoded) >= 40 and sha(encoded[:-32]) == encoded[-32:].hex(), path
    return encoded, Reader(encoded[:-32])


def key_record(path, identity, expected_key, magic):
    encoded, r = checked(path)
    assert 92 <= len(encoded) <= 188
    assert r.integer() == magic and r.integer() == 1 and r.identity() == identity
    length = r.integer(); assert 32 <= length <= 128
    key = r.take(length); r.end()
    assert key == expected_key
    assert isinstance(load_der_public_key(key), Ed25519PublicKey)
    return {'identity': identity, 'sha256': sha(encoded), 'fingerprint': sha(key)}


def decision(path, expected, reviewer, key, publisher_fingerprint, submitter, approved=True, reason="", require_name=True):
    encoded, r = checked(path)
    assert len(encoded) <= 2048
    assert r.integer() == 0x53475231 and r.integer() == 3
    candidate = r.take(32).hex()
    assert candidate == expected['metadata']['hash']
    if require_name: assert candidate == path.stem
    assert r.take(1) == bytes([1 if approved else 0])
    assert r.identity() == submitter and r.identity() == reviewer and r.long() > 0
    assert r.text() == reason and r.text() == publisher_fingerprint and r.text() == sha(key)
    assert r.take(r.short()) == key
    signature = r.take(r.short()); r.end()
    assert len(signature) == 64
    outcome = 'APPROVE' if approved else 'REJECT'
    statement = f'StarGenesis/ArenaReviewDecision/1\n{candidate}\n{reviewer}\n{outcome}\n{reason}'.encode()
    public = load_der_public_key(key); assert isinstance(public, Ed25519PublicKey)
    public.verify(signature, statement)
    return {'sha256': sha(encoded), 'candidate': candidate, 'reviewer': reviewer,
            'submitter': submitter, 'signature_verified': True,
            'signature_base64': base64.b64encode(signature).decode()}


def artifact(path, document, author, key):
    encoded = path.read_bytes(); r = Reader(encoded)
    assert len(encoded) <= 262144 + 512
    assert r.integer() == 0x53474431 and r.take(1) == b'\x01' and r.identity() == author
    fingerprint = r.take(64).decode('ascii'); assert fingerprint == sha(key)
    assert r.take(r.short()) == key
    size = r.integer(); assert 2 <= size <= 262144
    payload = r.take(size)
    assert json.loads(payload) == document and document['metadata']['author'] == author
    signature = r.take(64); r.end()
    statement = f'StarGenesis/DesignSignature/1\n{author}\n{fingerprint}\n{sha(payload)}'.encode()
    load_der_public_key(key).verify(signature, statement)
    return {'sha256': sha(encoded), 'signature_verified': True, 'author': author}


def offline_identity(name):
    value = bytearray(hashlib.md5(('OfflinePlayer:' + name).encode()).digest())
    value[6] = (value[6] & 15) | 48; value[8] = (value[8] & 63) | 128
    return str(uuid.UUID(bytes=bytes(value)))


def review_trust(directory, raw):
    directory = Path(directory)
    fixtures = directory / 'fixtures'; data = directory / 'plugins/StarGenesis'
    rows = {row['name']: row for row in raw['trust_records']}
    assert set(rows) == {'publisher', 'reviewer'}
    keys, records = {}, {}
    for name, magic in [('publisher', 0x53475431), ('reviewer', 0x53475254)]:
        row = rows[name]; key = base64.b64decode(row['public_key_base64'], validate=True); keys[name] = key
        for stage in ['original', 'restored']:
            path = fixtures / 'trust-snapshots' / f'{name}-{stage}.key'
            records[f'{name}-{stage}'] = key_record(path, row['id'], key, magic)
            assert sha(path.read_bytes()) == row['record_sha256']
    assert rows['reviewer']['id'] == raw['reviewer'] == offline_identity('SgRecoveryJudge')
    author = rows['publisher']['id']; assert author == offline_identity('SgRecoveryAuthor')
    assert sha(keys['reviewer']) == raw['reviewer_fingerprint']
    assert (data / 'design-trust' / (author + '.key')).read_bytes() == (
        fixtures / 'trust-snapshots/publisher-restored.key').read_bytes()
    assert not list((data / 'arena-review-trust').glob('*.key'))
    documents = {name: json.loads((fixtures / (name + '.json')).read_text())
                 for name in ['success', 'dependent', 'acl', 'revoked', 'dependency', 'shared']}
    artifacts = {name: artifact(fixtures / (name + '.sgdesign'), documents[name], author, keys['publisher'])
                 for name in ['success', 'dependent', 'revoked']}
    decisions = {}
    for name in ['success', 'dependent', 'acl', 'revoked']:
        document = documents[name]
        path = data / 'arena-reviews/decisions' / (document['metadata']['hash'] + '.decision')
        decisions[name] = decision(path, document, raw['reviewer'], keys['reviewer'],
                                   '' if name == 'acl' else sha(keys['publisher']),
                                   offline_identity('SgRecoveryEditor') if name == 'acl' else author)
        if name in raw['approvals']:
            assert decisions[name]['sha256'] == raw['approvals'][name]['decision_sha256']
            assert decisions[name]['signature_base64'] == raw['approvals'][name]['signature']
    assert len(list((data / 'arena-reviews/decisions').glob('*.decision'))) == 8
    pending = list((data / 'arena-reviews/pending').glob('*.submission')); assert len(pending) == 1
    encoded, r = checked(pending[0]); assert r.integer() == 0x53475231 and r.integer() == 3
    assert r.identity() == offline_identity('SgRecoveryEditor') and r.text() == '' and r.long() > 0
    assert json.loads(r.take(r.integer())) == documents['acl']; r.end()
    assert sha(encoded) == raw['approvals']['acl']['pending_sha256']
    releases = {path.stem: json.loads(path.read_text()) for path in (data / 'published-designs').glob('*/*.json')}
    for name in ['success', 'dependent', 'revoked', 'dependency', 'shared']:
        doc = documents[name]; metadata = doc['metadata']
        assert releases[metadata['version'] + '-' + metadata['hash']] == doc
    acl = documents['acl']['metadata']
    assert acl['version'] + '-' + acl['hash'] not in releases
    return {'trust_snapshot_count': len(records), 'trust_snapshots': records,
            'signed_artifacts': artifacts, 'signed_decisions': decisions,
            'pending_editor_submission_preserved': True,
            'reviewer_pin_revoked_but_existing_signed_decisions_valid': True,
            'publisher_pin_restored_exactly': True}


def review_previous(directory, raw):
    result = review_trust(directory, raw)
    directory = Path(directory); snapshots = directory / 'fixtures/review-snapshots'
    document = json.loads((directory / 'fixtures/success.json').read_text())
    key = next(r for r in raw['trust_records'] if r['name'] == 'publisher')
    actual = {}
    final_decision = directory / 'plugins/StarGenesis/arena-reviews/decisions' / (document['metadata']['hash'] + '.decision')
    for name in ['approved', 'restored']:
        path = snapshots / (name + '.decision')
        assert path.read_bytes() == final_decision.read_bytes()
        assert sha(path.read_bytes()) == raw['approvals']['success']['decision_sha256']
        actual[name + '.decision'] = sha(path.read_bytes())
        path = snapshots / (name + '.submission')
        encoded, r = checked(path)
        assert r.integer() == 0x53475231 and r.integer() == 3
        assert r.identity() == key['id'] and r.text() == sha(base64.b64decode(key['public_key_base64']))
        assert r.long() > 0 and json.loads(r.take(r.integer())) == document
        r.end()
        assert sha(encoded) == raw['approvals']['success']['pending_sha256']
        actual[name + '.submission'] = sha(encoded)
    assert not (directory / 'plugins/StarGenesis/arena-reviews/pending' / (document['metadata']['hash'] + '.submission')).exists()
    result['review_snapshots'] = actual
    result['review_snapshot_count'] = len(actual)
    result['original_approval_preserved_across_access_faults_and_recovery'] = True
    return result


def canonical(value):
    if isinstance(value, dict):
        result = {key: canonical(value[key]) for key in sorted(value)}
        if isinstance(result.get('editors'), list): result['editors'] = sorted(result['editors'])
        return result
    if isinstance(value, list): return [canonical(item) for item in value]
    assert value is None or isinstance(value, (str, int, bool))
    return value


def content_hash(document):
    copy = json.loads(json.dumps(document)); del copy['metadata']['hash']
    encoded = json.dumps(canonical(copy), ensure_ascii=False, separators=(',', ':')).encode()
    return sha(encoded)


def review_published(directory, raw):
    result = review_previous(directory, raw)
    directory = Path(directory); fixtures = directory / 'fixtures'
    snapshots = fixtures / 'published-snapshots'; data = directory / 'plugins/StarGenesis'
    dependency = json.loads((fixtures / 'dependency.json').read_text())
    document = json.loads((fixtures / 'dependent.json').read_text())
    publisher = next(r for r in raw['trust_records'] if r['name'] == 'publisher')
    actual = {}
    for name in ['before', 'after']:
        path = snapshots / ('dependency-' + name + '.json')
        assert json.loads(path.read_text()) == dependency
        assert content_hash(dependency) == dependency['metadata']['hash']
        actual[path.name] = sha(path.read_bytes())
    assert actual['dependency-before.json'] == actual['dependency-after.json']
    final_decision = data / 'arena-reviews/decisions' / (document['metadata']['hash'] + '.decision')
    for name in ['approved', 'restored']:
        path = snapshots / (name + '.decision')
        assert path.read_bytes() == final_decision.read_bytes()
        assert sha(path.read_bytes()) == raw['approvals']['dependent']['decision_sha256']
        actual[path.name] = sha(path.read_bytes())
        path = snapshots / (name + '.submission'); encoded, r = checked(path)
        assert r.integer() == 0x53475231 and r.integer() == 3 and r.identity() == publisher['id']
        assert r.text() == sha(base64.b64decode(publisher['public_key_base64'])) and r.long() > 0
        assert json.loads(r.take(r.integer())) == document; r.end()
        assert sha(encoded) == raw['approvals']['dependent']['pending_sha256']
        actual[path.name] = sha(encoded)
    releases = {}
    for path in (data / 'published-designs').glob('*/*.json'):
        doc = json.loads(path.read_text()); meta = doc['metadata']
        assert content_hash(doc) == meta['hash']
        assert path.parent.name == sha(meta['id']['value'].encode())
        assert path.name == meta['version'] + '-' + meta['hash'] + '.json'
        releases[str(path.relative_to(data / 'published-designs'))] = sha(path.read_bytes())
    assert len(releases) == 9
    result.update(published_snapshots=actual, published_snapshot_count=len(actual),
                  validated_release_paths=releases, release_content_hashes_independently_recomputed=True,
                  dependency_and_original_approval_preserved_across_access_faults=True)
    return result


def submission(path, expected, author, fingerprint):
    encoded, r = checked(path)
    assert 64 <= len(encoded) <= 262144 + 512
    assert r.integer() == 0x53475231 and r.integer() == 3
    assert r.identity() == author and r.text() == fingerprint and r.long() > 0
    size = r.integer(); assert 2 <= size <= 262144
    actual = json.loads(r.take(size)); r.end()
    assert actual == expected and content_hash(actual) == actual['metadata']['hash']
    return {'sha256': sha(encoded), 'candidate': actual['metadata']['hash'], 'submitter': author}


def review(directory, raw):
    result = review_published(directory, raw)
    directory = Path(directory); fixtures = directory / 'fixtures'; data = directory / 'plugins/StarGenesis'
    info = raw['review_paths']; reason = info['reason']; reviewer = raw['reviewer']
    keys = {row['name']: base64.b64decode(row['public_key_base64'], validate=True) for row in raw['trust_records']}
    author = offline_identity('SgRecoveryAuthor'); fingerprint = sha(keys['publisher'])
    documents = {name: json.loads((fixtures / ('paths-' + name + '.json')).read_text())
                 for name in ['published', 'rejected', 'fresh', 'new']}
    documents['awaiting'] = json.loads((fixtures / 'success.json').read_text())
    for name, candidate in documents.items():
        assert content_hash(candidate) == candidate['metadata']['hash']
        if name == 'awaiting': continue
        entry = info['candidates'][name]; approved = name in ['published', 'new']
        assert entry['hash'] == candidate['metadata']['hash'] and entry['author'] == author
        row = decision(data / 'arena-reviews/decisions' / (entry['hash'] + '.decision'), candidate,
                       reviewer, keys['reviewer'], fingerprint, author, approved, '' if approved else reason)
        assert row['signature_base64'] == entry['approve_signature' if approved else 'reject_signature']
        result['signed_decisions']['paths-' + name] = row
        result['signed_artifacts']['paths-' + name] = artifact(fixtures / ('paths-' + name + '.sgdesign'),
                                                              candidate, author, keys['publisher'])
        assert not (data / 'arena-reviews/pending' / (entry['hash'] + '.submission')).exists()
        release = data / 'published-designs' / sha(candidate['metadata']['id']['value'].encode()) / (
            candidate['metadata']['version'] + '-' + entry['hash'] + '.json')
        assert release.exists() == approved
        if approved: assert json.loads(release.read_text()) == candidate
    expected_faults = {(component, kind) for component in ['data', 'reviews', 'pending', 'decisions']
                       for kind in ['link', 'dangling', 'file']}
    expected_faults |= {(component, kind) for component in ['published-record', 'rejected-record']
                        for kind in ['link', 'dangling', 'directory']}
    assert len(info['faults']) == 18
    assert {(row['component'], row['kind']) for row in info['faults']} == expected_faults
    assert all(row['substitution_preserved'] for row in info['faults'])
    snapshots = fixtures / 'review-path-snapshots'; original = snapshots / 'original'
    names = {'awaiting.submission', 'awaiting.decision', 'fresh.submission', 'published.submission',
             'published.decision', 'published.json', 'rejected.submission', 'rejected.decision'}
    labels = {'original'} | {row['label'] for row in info['faults']}
    assert len(info['snapshots']) == 19 and {row['label'] for row in info['snapshots']} == labels
    decoded = {}
    for row in info['snapshots']:
        assert {file['name'] for file in row['files']} == names and len(row['files']) == len(names)
        for file in row['files']:
            path = snapshots / row['label'] / file['name']; encoded = path.read_bytes()
            assert encoded == (original / file['name']).read_bytes()
            assert sha(encoded) == file['sha256'] and len(encoded) == file['bytes']
            # Absolute runtime paths in the result are provenance only; all reads use this archive.
            assert Path(file['path']).parts[-4:] == path.parts[-4:]
            name = path.stem; candidate = documents[name]
            if path.suffix == '.submission':
                record = submission(path, candidate, author, fingerprint)
            elif path.suffix == '.decision':
                approved = name != 'rejected'
                record = decision(path, candidate, reviewer, keys['reviewer'], fingerprint, author,
                                  approved, '' if approved else reason, False)
                final = data / 'arena-reviews/decisions' / (candidate['metadata']['hash'] + '.decision')
                assert encoded == final.read_bytes()
            else:
                assert json.loads(encoded) == candidate and content_hash(candidate) == candidate['metadata']['hash']
                record = {'sha256': sha(encoded), 'candidate': candidate['metadata']['hash']}
            decoded[str(path.relative_to(snapshots))] = record
    for name in ['published', 'rejected', 'fresh', 'new']:
        candidate = documents[name]
        final = data / 'arena-reviews/decisions' / (candidate['metadata']['hash'] + '.decision')
        assert (snapshots / 'final' / (name + '.decision')).read_bytes() == final.read_bytes()
        if name in ['published', 'new']:
            assert json.loads((snapshots / 'final' / (name + '.json')).read_text()) == candidate
    assert not list((fixtures / 'review-path-backups').glob('*'))
    result.update(path_snapshots=decoded, path_snapshot_count=len(decoded), path_fault_count=len(info['faults']),
                  terminal_decisions_unchanged=True, first_decisions_after_repair_verified=True)
    return result
