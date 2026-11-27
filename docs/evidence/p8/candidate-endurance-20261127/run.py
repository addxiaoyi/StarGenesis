from datetime import datetime, timezone
from pathlib import Path
import hashlib
import json
import os
import subprocess

WORK = Path(__file__).resolve().parent
REPO = WORK.parent.parent
plan = json.loads((WORK / 'plan.json').read_text())
for name, digest in plan['sources'].items():
    assert hashlib.sha256((REPO / name).read_bytes()).hexdigest() == digest
    assert hashlib.sha256((WORK / 'source' / name).read_bytes()).hexdigest() == digest
assert hashlib.sha256((WORK / 'java21.jar').read_bytes()).hexdigest() == plan['plugin_sha256']
record = {'command': plan['command'], 'coordinator_pid': os.getpid(),
          'started_at': datetime.now(timezone.utc).isoformat()}
path = WORK / 'worker.json'
assert not path.exists()
with (WORK / 'worker.log').open('x') as log:
    child = subprocess.Popen(plan['command'], cwd=REPO, stdout=log, stderr=subprocess.STDOUT,
                             env={**os.environ, 'JAVA_TOOL_OPTIONS': '-Xmx192m -XX:ActiveProcessorCount=2'})
    record['worker_pid'] = child.pid
    path.write_text(json.dumps(record, indent=2) + '\n')
    print(json.dumps(record), flush=True)
    record['exit_code'] = child.wait()
record['finished_at'] = datetime.now(timezone.utc).isoformat()
path.write_text(json.dumps(record, indent=2) + '\n')
print(json.dumps({'exit_code': record['exit_code'], 'result': str(WORK / 'result.json')}), flush=True)
raise SystemExit(record['exit_code'])
