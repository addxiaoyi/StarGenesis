from datetime import datetime, timezone
from pathlib import Path
import hashlib
import json
import sys
import tempfile

root = Path(__file__).resolve().parents[2]
work = Path(__file__).resolve().parent
inputs = root / '.work/rc5-build/inputs'
sys.path.insert(0, str(root / 'scripts'))
import prepare_helstera_api as helstera
import prepare_cookery_api as cookery
import prepare_craftengine_api as craftengine

def sha(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()

result = {'passed': False, 'at': datetime.now(timezone.utc).isoformat(), 'providers': {}}
for name in ('helstera', 'cookery', 'craftengine'):
    lock_path = root / 'scripts' / f'{name}-api-lock.json'
    lock = json.loads(lock_path.read_text(encoding='utf-8'))
    if name == 'craftengine':
        artifacts = {}
        for filename, expected in lock['files'].items():
            path = inputs / name / filename
            craftengine.verified_bytes(path.read_bytes(), expected)
            artifacts[filename] = {'bytes': path.stat().st_size, 'sha256': sha(path)}
        record = {'version': lock['version'], 'artifacts': artifacts}
    else:
        archive = inputs / (name + '.zip')
        source_lock = dict(lock)
        with tempfile.TemporaryDirectory(prefix='rc6-input-') as temporary:
            destination = Path(temporary)
            if name == 'helstera':
                source_lock['files'] = {**lock['files'], **lock['runtimeFiles']}
                helstera.extract_locked(archive, destination, source_lock)
                helstera.apply_locked_patch(destination, lock)
            else:
                cookery.extract_locked(destination, source_lock, archive_path=archive)
        record = {'revision': lock['revision'], 'filesVerified': len(source_lock['files']),
                  'archiveSha256': sha(archive), 'archiveBytes': archive.stat().st_size}
    result['providers'][name] = {**record, 'lockSha256': sha(lock_path)}
result['passed'] = True
result['scope'] = 'Cached raw source/artifact identities and the locked Helstera patch verified. No Java compilation, upstream test run, runtime or acceptance is claimed.'
(work / 'dependency-input-preflight.json').write_text(json.dumps(result, indent=2) + '\n')
print(json.dumps(result, indent=2))
