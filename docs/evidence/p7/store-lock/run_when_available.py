from pathlib import Path
import subprocess
import sys
import time

work = Path(__file__).resolve().parent
deadline = time.monotonic() + 180
while True:
    result = subprocess.run([sys.executable, str(work / 'validate.py'), *sys.argv[1:]])
    if result.returncode != 2:
        raise SystemExit(result.returncode)
    if time.monotonic() >= deadline:
        print('No safe unit-test slot available within this attempt', flush=True)
        raise SystemExit(2)
    time.sleep(5)
