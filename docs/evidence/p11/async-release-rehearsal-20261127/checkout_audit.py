"""Check Git's actual indexed evidence bytes under both autocrlf modes."""
from pathlib import Path
import hashlib
import json
import subprocess
import sys
import tempfile

repo = Path(sys.argv[1]).resolve()
manifest = Path(sys.argv[2])
output = Path(sys.argv[3]).resolve()
assert not manifest.is_absolute() and not output.exists()
summary = json.loads((repo / manifest).read_text())
files = [row['path'] for row in summary['files']] + [str(manifest)]
digest = lambda data: hashlib.sha256(data).hexdigest()
for name in files:
    indexed = subprocess.check_output(['git', 'show', ':' + name], cwd=repo)
    assert indexed == (repo / name).read_bytes(), name + ' is not staged byte-for-byte'
report = {'passed': True, 'manifest_sha256': digest((repo / manifest).read_bytes()),
          'root_attributes_sha256': digest((repo / '.gitattributes').read_bytes()),
          'files_per_checkout': len(summary['files']), 'checks': []}
with tempfile.TemporaryDirectory(prefix='sg-release-checkout-') as temporary:
    for autocrlf in ['false', 'true']:
        target = Path(temporary) / autocrlf
        target.mkdir()
        command = ['git', '-c', 'core.autocrlf=' + autocrlf, 'checkout-index', '-z',
                   '--stdin', '--prefix=' + str(target) + '/']
        result = subprocess.run(command, cwd=repo, input='\0'.join(files) + '\0',
                                text=True, capture_output=True)
        assert result.returncode == 0, result.stderr
        mismatches = []
        for row in summary['files']:
            raw = (target / row['path']).read_bytes()
            if len(raw) != row['bytes'] or digest(raw) != row['sha256']:
                mismatches.append({'path': row['path'], 'expected_bytes': row['bytes'],
                                   'actual_bytes': len(raw), 'expected_sha256': row['sha256'],
                                   'actual_sha256': digest(raw)})
        assert (target / manifest).read_bytes() == (repo / manifest).read_bytes()
        audit = subprocess.run(['python3', '-B', str(target / manifest.with_suffix('') / 'portable_audit.py'),
                                str(target / manifest)], cwd='/', text=True, capture_output=True)
        passed = not mismatches and audit.returncode == 0
        report['passed'] &= passed
        report['checks'].append({'core_autocrlf': autocrlf, 'byte_exact': not mismatches,
                                 'mismatches': mismatches, 'cwd': '/', 'audit_exit_code': audit.returncode,
                                 'portable_audit': json.loads(audit.stdout) if audit.returncode == 0 else None,
                                 'stderr': audit.stderr})
report['scope'] = ('Actual Git index checkout on Linux with core.autocrlf=false and true; '
                   'checks all archive bytes and runs the relocated semantic audit. '
                   'This does not execute Windows binaries or repeat runtime workloads.')
with output.open('x') as stream:
    json.dump(report, stream, indent=2)
    stream.write('\n')
print(json.dumps(report, indent=2))
sys.exit(0 if report['passed'] else 1)
