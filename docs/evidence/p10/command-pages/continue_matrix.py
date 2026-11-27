from pathlib import Path
import subprocess
import sys
import time

work = Path(__file__).resolve().parent
deadline = time.monotonic() + 1800
while True:
    result = subprocess.run([sys.executable, str(work / 'matrix.py')])
    if result.returncode != 2 or time.monotonic() >= deadline:
        raise SystemExit(result.returncode)
    print('Matrix waiting for safe resource admission; completed batches are preserved.', flush=True)
    time.sleep(10)
