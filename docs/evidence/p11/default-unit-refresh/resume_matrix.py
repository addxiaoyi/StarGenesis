from datetime import datetime, timezone
from pathlib import Path
import json
import subprocess
import sys
import time

work = Path(__file__).resolve().parent
root = work.parents[1]
deadline = time.monotonic() + 1800
while True:
    started = datetime.now(timezone.utc).isoformat()
    completed = subprocess.run([sys.executable, str(work / 'matrix.py')], cwd=root)
    matrix = json.loads((work / 'matrix.json').read_text(encoding='utf-8'))
    attempt = dict(startedAt=started, endedAt=datetime.now(timezone.utc).isoformat(),
                   exitCode=completed.returncode, passed=matrix['passed'],
                   pendingBatch=matrix.get('pendingBatch'), completedBatches=len(matrix['batches']))
    with (work / 'matrix-attempts.jsonl').open('a', encoding='utf-8') as stream:
        stream.write(json.dumps(attempt) + '\n')
    if completed.returncode == 0:
        assert matrix['passed']
        break
    pending = matrix.get('pendingBatch')
    if completed.returncode != 2 or not pending or not pending['notStarted']:
        raise SystemExit(completed.returncode)
    assert not (work / pending['label'] / 'result.json').exists()
    if time.monotonic() >= deadline:
        raise SystemExit(2)
    print(json.dumps(dict(resumingAfterResourceDeferral=pending['label'])), flush=True)
    time.sleep(5)
