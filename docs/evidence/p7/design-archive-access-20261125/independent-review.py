"""Independent canonical blueprint, package identity and Ed25519 signature review.

Requires Python cryptography; never loads a plugin class or launches Minecraft.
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


def review(directory, raw):
    directory = Path(directory); fixtures = directory / 'fixtures'
    info = raw['artifact']; key = base64.b64decode(info['publicKeyBase64'], validate=True)
    assert sha(key) == info['keyFingerprint']
    docbytes = (fixtures / 'blueprint.json').read_bytes(); document = json.loads(docbytes)
    assert sha(docbytes) == info['document_sha256']
    assert docbytes == json.dumps(canonical(document), ensure_ascii=False, separators=(',', ':')).encode()
    assert document['metadata']['author'] == info['author']
    assert content_hash(document) == document['metadata']['hash']
    packages = {}
    paths = [fixtures / name for name in ['blueprint.sgdesign','archive-before.sgdesign','archive-after.sgdesign']]
    stored = directory / 'plugins/StarGenesis/design-library' / (info['hash'] + '.sgdesign')
    paths.append(stored)
    for path in paths:
        result = artifact(path, document, info['author'], key)
        assert result['sha256'] == info['hash']
        packages[str(path.relative_to(directory))] = result
    assert len(list(stored.parent.glob('*.sgdesign'))) == 1
    trust = directory / 'plugins/StarGenesis/design-trust'
    assert not list(trust.glob('*.key'))
    return {'verified_package_copies': packages, 'package_copy_count': len(packages),
            'archive_preserved_exactly': True, 'publisher_revocation_persisted': True,
            'design_content_hash_independently_verified': document['metadata']['hash'],
            'public_key_fingerprint': sha(key)}
