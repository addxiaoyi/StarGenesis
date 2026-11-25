#!/usr/bin/env python3
"""Fetch the pinned Linux/amd64 etcd binary used by local/CI fault tests; never starts a service."""
import argparse
import hashlib
import json
from pathlib import Path
import platform
import tarfile
import urllib.request

VERSION = '3.7.4'
ARCHIVE_SHA256 = 'a0d47d07d081c12611fe69dc81a16ae8dd758401c0fe3a83d508823a1dac558e'
BINARY_SHA256 = '6fcf4a133e477a2340c59a287461b4988f0ed5c7559ff4750a8695ac41ae5a2a'


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--directory', required=True)
    args = parser.parse_args()
    if platform.system() != 'Linux' or platform.machine() not in ('x86_64', 'amd64'):
        parser.error('This pinned test distribution is Linux/amd64 only; supply your own verified etcd on other platforms')
    directory = Path(args.directory).resolve()
    directory.mkdir(parents=True, exist_ok=True)
    archive = directory / f'etcd-v{VERSION}-linux-amd64.tar.gz'
    binary = directory / 'etcd'
    url = f'https://github.com/etcd-io/etcd/releases/download/v{VERSION}/{archive.name}'
    if not archive.exists():
        with urllib.request.urlopen(url, timeout=45) as response:
            data = response.read(40_000_001)
        if len(data) > 40_000_000 or hashlib.sha256(data).hexdigest() != ARCHIVE_SHA256:
            raise ValueError('Downloaded etcd archive failed its pinned SHA-256 check')
        with archive.open('xb') as output:
            output.write(data)
    if hashlib.sha256(archive.read_bytes()).hexdigest() != ARCHIVE_SHA256:
        raise ValueError('Existing etcd archive differs from the pinned release')
    with tarfile.open(archive) as package:
        member = package.getmember(f'etcd-v{VERSION}-linux-amd64/etcd')
        if not member.isfile() or member.size > 60_000_000:
            raise ValueError('Unexpected etcd archive member')
        data = package.extractfile(member).read()
    if hashlib.sha256(data).hexdigest() != BINARY_SHA256:
        raise ValueError('Pinned etcd executable hash mismatch')
    if binary.exists():
        if binary.is_symlink() or hashlib.sha256(binary.read_bytes()).hexdigest() != BINARY_SHA256:
            raise ValueError('Refusing to replace a different existing executable')
    else:
        with binary.open('xb') as output:
            output.write(data)
        binary.chmod(0o755)
    print(json.dumps({'version': VERSION, 'url': url, 'archive_sha256': ARCHIVE_SHA256,
                      'binary_sha256': BINARY_SHA256, 'binary': str(binary)}))


if __name__ == '__main__':
    main()
