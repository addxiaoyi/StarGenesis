from pathlib import Path
import subprocess
import sys
import time

work = Path(__file__).resolve().parent
deadline = time.monotonic() + 180
attempts = 0
while True:
    attempts += 1
    result = subprocess.run([sys.executable, str(work / 'validate.py'), *sys.argv[1:]], capture_output=True, text=True)
    if result.returncode != 2:
        print(result.stdout, end='', flush=True)
        print(result.stderr, end='', file=sys.stderr, flush=True)
        raise SystemExit(result.returncode)
    if attempts == 1:
        print(result.stdout, end='', flush=True)
    if time.monotonic() >= deadline:
        print('No safe unit-test slot after ' + str(attempts) + ' admission checks; details in admission.jsonl', flush=True)
        raise SystemExit(2)
    time.sleep(5)
