"""Verify a compact evidence archive in a temporary directory, without touching runtime state."""
from pathlib import Path
import hashlib
import json
import subprocess
import sys
import tarfile
import tempfile

root = Path(sys.argv[1]) if len(sys.argv) > 1 else Path(__file__).resolve().parent
manifest = json.loads((root / 'archive-checksums.json').read_text())
for name, expected in manifest.items():
    assert hashlib.sha256((root / name).read_bytes()).hexdigest() == expected, name
with tempfile.TemporaryDirectory(prefix='stargenesis-blueprint-graph-audit-') as temporary:
    destination = Path(temporary)
    with tarfile.open(root / 'raw-evidence.tar.gz') as archive:
        archive.extractall(destination, filter='data')
    for name in ['benchmark-results.json', 'production.patch', 'BlueprintGraphProbe.java']:
        assert (root / name).read_bytes() == (destination / name).read_bytes(), name
    command = [sys.executable, '-B', str(destination / 'audit_evidence.py'), str(destination)]
    subprocess.run(command, check=True)
