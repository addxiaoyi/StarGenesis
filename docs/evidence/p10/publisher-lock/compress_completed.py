from datetime import datetime, timezone
from pathlib import Path
import hashlib
import json
import shutil
import stat
import subprocess

root = Path(__file__).resolve().parents[2]
work = Path(__file__).resolve().parent
output = work / 'compression.json'
assert not output.exists()
folders = [root / '.work' / name for name in ('radio-lifecycle-live', 'match-admin-validated', 'rc4-live', 'match-admin-final')]
processes = subprocess.check_output(['powershell', '-NoProfile', '-Command',
    "Get-CimInstance Win32_Process -Filter \"Name = 'java.exe' OR Name = 'python.exe' OR Name = 'node.exe'\" | Select-Object ProcessId,CommandLine | ConvertTo-Json -Compress"], text=True)
for folder in folders:
    assert folder.resolve() == folder and folder.is_relative_to(root / '.work') and folder.is_dir()
    assert not folder.lstat().st_file_attributes & stat.FILE_ATTRIBUTE_REPARSE_POINT
    assert str(folder).lower().replace('\\', '\\\\') not in processes.lower()
    for path in folder.rglob('*'): assert not path.lstat().st_file_attributes & stat.FILE_ATTRIBUTE_REPARSE_POINT, path
def sha(path):
    value = hashlib.sha256()
    with path.open('rb') as stream:
        while chunk := stream.read(1048576): value.update(chunk)
    return value.hexdigest()
def hashes(folder):
    return {path.relative_to(folder).as_posix(): sha(path) for path in sorted(folder.rglob('*')) if path.is_file()}
record = dict(startedAt=datetime.now(timezone.utc).isoformat(), passed=False,
              freeBefore=shutil.disk_usage(root).free, folders=[])
for folder in folders:
    before = hashes(folder)
    print(json.dumps(dict(prepared=str(folder.relative_to(root)), files=len(before))), flush=True)
    completed = subprocess.run(['compact.exe', '/C', '/S:' + str(folder), '/I', '/Q'], cwd=folder, capture_output=True)
    assert completed.returncode == 0, (completed.stdout, completed.stderr)
    assert hashes(folder) == before
    record['folders'].append(dict(folder=str(folder.relative_to(root)), hashes=before))
    print(json.dumps(dict(verified=str(folder.relative_to(root)), files=len(before), free=shutil.disk_usage(root).free)), flush=True)
record.update(passed=True, endedAt=datetime.now(timezone.utc).isoformat(), freeAfter=shutil.disk_usage(root).free)
output.write_text(json.dumps(record, indent=2) + '\n')
print(json.dumps(dict(passed=True, files=sum(len(row['hashes']) for row in record['folders']), freeBefore=record['freeBefore'], freeAfter=record['freeAfter'])), flush=True)
