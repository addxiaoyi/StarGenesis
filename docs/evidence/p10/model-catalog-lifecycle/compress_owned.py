from datetime import datetime, timezone
from pathlib import Path
import hashlib
import json
import shutil
import subprocess

root = Path(__file__).resolve().parents[2]
work = Path(__file__).resolve().parent
targets = [root / '.work/live-lifecycle', root / '.work/craftengine-bridge']
def sha(path):
    digest = hashlib.sha256()
    with path.open('rb') as stream:
        for data in iter(lambda: stream.read(1024 * 1024), b''): digest.update(data)
    return digest.hexdigest()
def inventory():
    result = {}
    for target in targets:
        assert target.resolve().is_relative_to((root / '.work').resolve())
        assert target.is_dir() and not target.is_symlink() and not target.is_junction()
        for path in target.rglob('*'):
            assert not path.is_symlink() and not path.is_junction(), path
            if path.is_file(): result[path.relative_to(root).as_posix()] = dict(bytes=path.stat().st_size, sha256=sha(path))
    return result

assert not (work / 'space-before.json').exists()
processes = subprocess.check_output(['powershell','-NoProfile','-Command',
    "@(Get-CimInstance Win32_Process -Filter \"Name='java.exe' OR Name='javaw.exe'\" | ForEach-Object { $_.CommandLine }) | ConvertTo-Json -Compress"], text=True).strip()
commands = json.loads(processes) if processes else []
if isinstance(commands, str): commands = [commands]
assert all(not any(str(target).lower() in (command or '').lower() for target in targets) for command in commands)
before = inventory()
(work / 'space-before.json').write_text(json.dumps(before, indent=2) + '\n')
record = dict(startedAt=datetime.now(timezone.utc).isoformat(), freeBytesBefore=shutil.disk_usage(root).free,
              targets=[str(t) for t in targets], files=len(before), logicalBytes=sum(v['bytes'] for v in before.values()),
              calls=[], verifiedUnchanged=False)
print(json.dumps(dict(capturedFiles=len(before), logicalMiB=record['logicalBytes']//1048576,
                     freeMiB=record['freeBytesBefore']//1048576)), flush=True)
try:
    for index, target in enumerate(targets):
        cmd = ['compact.exe','/c','/exe:lzx','/i','/q','/s:'+str(target)]
        with (work / f'compression-{index}.log').open('wb') as log:
            completed = subprocess.run(cmd, cwd=target, stdout=log, stderr=subprocess.STDOUT)
        record['calls'].append(dict(command=cmd, exitCode=completed.returncode))
    after = inventory()
    record['verifiedUnchanged'] = before == after
    record['changed'] = [n for n in before if before[n] != after.get(n)]
    record['added'] = sorted(after.keys()-before.keys())
finally:
    record.update(endedAt=datetime.now(timezone.utc).isoformat(), freeBytesAfter=shutil.disk_usage(root).free)
    (work / 'compression.json').write_text(json.dumps(record, indent=2) + '\n')
    print(json.dumps(record, indent=2), flush=True)
assert record['verifiedUnchanged'] and all(row['exitCode']==0 for row in record['calls'])
