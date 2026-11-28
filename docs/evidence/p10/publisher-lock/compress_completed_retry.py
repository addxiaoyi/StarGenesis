from datetime import datetime, timezone
from pathlib import Path
import hashlib
import json
import shutil
import stat
import subprocess

root = Path(__file__).resolve().parents[2]
work = Path(__file__).resolve().parent
folder = root / '.work/match-admin-validated'
output = work / 'compression-retry.json'
before_file = work / 'compression-retry-before.json'
assert not output.exists() and not before_file.exists()
assert folder.resolve() == folder and folder.is_relative_to(root / '.work') and folder.is_dir()
for path in (folder, *folder.rglob('*')):
    assert not path.lstat().st_file_attributes & stat.FILE_ATTRIBUTE_REPARSE_POINT, path
processes = subprocess.check_output(['powershell', '-NoProfile', '-Command',
    "Get-CimInstance Win32_Process -Filter \"Name = 'java.exe' OR Name = 'python.exe' OR Name = 'node.exe'\" | Select-Object ProcessId,CommandLine | ConvertTo-Json -Compress"], text=True)
assert str(folder).lower().replace('\\', '\\\\') not in processes.lower()

def hashes():
    result = {}
    for path in sorted(folder.rglob('*')):
        if path.is_file():
            digest = hashlib.sha256()
            with path.open('rb') as stream:
                while chunk := stream.read(1048576):
                    digest.update(chunk)
            result[path.relative_to(folder).as_posix()] = dict(sha256=digest.hexdigest(), bytes=path.stat().st_size)
    return result

record = dict(startedAt=datetime.now(timezone.utc).isoformat(), passed=False,
              directory=str(folder.relative_to(root)), freeBefore=shutil.disk_usage(root).free)
before = hashes()
before_file.write_text(json.dumps(before, indent=2) + '\n', encoding='utf-8')
assert json.loads(before_file.read_text(encoding='utf-8')) == before
output.write_text(json.dumps(record, indent=2) + '\n', encoding='utf-8')
print(json.dumps(dict(prepared=record['directory'], files=len(before))), flush=True)
with (work / 'compression-retry.log').open('xb') as log:
    completed = subprocess.run(['compact.exe', '/C', '/S:' + str(folder), '/I', '/Q'], cwd=folder,
                               stdout=log, stderr=subprocess.STDOUT)
record.update(compactExitCode=completed.returncode)
output.write_text(json.dumps(record, indent=2) + '\n', encoding='utf-8')
assert completed.returncode == 0
after = hashes()
assert after == before
record.update(passed=True, endedAt=datetime.now(timezone.utc).isoformat(), files=len(after),
              bytes=sum(entry['bytes'] for entry in after.values()),
              freeAfter=shutil.disk_usage(root).free, hashesFile=before_file.name,
              sourceBytesUnchanged=True)
output.write_text(json.dumps(record, indent=2) + '\n', encoding='utf-8')
print(json.dumps(record), flush=True)
