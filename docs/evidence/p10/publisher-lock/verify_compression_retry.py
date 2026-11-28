from datetime import datetime, timezone
from pathlib import Path
import hashlib
import json
import shutil

root = Path(__file__).resolve().parents[2]
work = Path(__file__).resolve().parent
folder = root / '.work/match-admin-validated'
output = work / 'compression-retry-verify.json'
assert not output.exists()
before = json.loads((work / 'compression-retry-before.json').read_text(encoding='utf-8'))
record = dict(startedAt=datetime.now(timezone.utc).isoformat(), passed=False,
              directory=str(folder.relative_to(root)), freeBefore=shutil.disk_usage(root).free,
              checkedFiles=0, failures=[])
try:
    files = {path.relative_to(folder).as_posix(): path for path in folder.rglob('*') if path.is_file()}
    assert set(files) == set(before), 'File inventory changed'
    for name in sorted(files):
        path = files[name]
        try:
            digest = hashlib.sha256()
            with path.open('rb') as stream:
                while chunk := stream.read(262144):
                    digest.update(chunk)
            assert dict(sha256=digest.hexdigest(), bytes=path.stat().st_size) == before[name], name
            record['checkedFiles'] += 1
        except Exception as failure:
            record['failures'].append(dict(file=name, error=repr(failure), winerror=getattr(failure, 'winerror', None)))
            raise
    record['passed'] = True
finally:
    record.update(endedAt=datetime.now(timezone.utc).isoformat(), freeAfter=shutil.disk_usage(root).free)
    output.write_text(json.dumps(record, indent=2) + '\n', encoding='utf-8')
    print(json.dumps(record), flush=True)
