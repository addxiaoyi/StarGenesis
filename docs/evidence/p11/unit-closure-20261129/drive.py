from pathlib import Path
import json
import subprocess
import sys
import time

root = Path(__file__).resolve().parents[2]
work = Path(__file__).resolve().parent
deadline = time.monotonic() + 1200
pending = root / '.work/lab-command-lifecycle/final-25/result.json'
while True:
    result = json.loads(pending.read_text(encoding='utf-8')) if pending.exists() else {}
    if result.get('passed'):
        break
    if 'cases' in result or time.monotonic() >= deadline:
        raise SystemExit('Focused JDK25 validation did not pass; evidence retained.')
    time.sleep(5)
steps = [
    [str(root / '.work/lab-command-lifecycle/archive.py')],
    [str(root / '.work/lab-command-lifecycle/verify.py')],
    [str(work / 'run.py'), '--jdk', '21'],
    [str(work / 'run.py'), '--jdk', '25'],
    [str(work / 'archive.py')],
    [str(work / 'verify.py')],
]
for i, args in enumerate(steps):
    record = dict(step=i, command=[sys.executable, *args])
    (work / 'drive-status.json').write_text(json.dumps(record, indent=2) + '\n')
    print(json.dumps(record), flush=True)
    completed = subprocess.run([sys.executable, *args], cwd=root)
    if completed.returncode:
        record['exitCode'] = completed.returncode
        (work / 'drive-status.json').write_text(json.dumps(record, indent=2) + '\n')
        raise SystemExit(completed.returncode)
(work / 'drive-status.json').write_text(json.dumps(dict(passed=True, steps=len(steps))) + '\n')
print('Complete current unit matrix and evidence verification passed.', flush=True)
