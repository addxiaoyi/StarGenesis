from pathlib import Path
import json
import subprocess
import sys
import time

work = Path(__file__).resolve().parent
for version in ('21',):
    label = 'full-' + version
    if (work / label / 'result.json').is_file():
        assert json.loads((work / label / 'result.json').read_text())['passed']
        continue
    deadline = time.monotonic() + 180
    while True:
        result = subprocess.run([sys.executable, str(work / 'validate.py'), '--label', label, '--jdk', version, '--full'],
                                capture_output=True, text=True)
        if result.returncode != 2:
            print(result.stdout, end='', flush=True)
            print(result.stderr, end='', file=sys.stderr, flush=True)
            if result.returncode:
                raise SystemExit(result.returncode)
            break
        if time.monotonic() >= deadline:
            print('No safe test slot for ' + label + '; admission details retained', flush=True)
            raise SystemExit(2)
        time.sleep(5)

# Preserve the failed full Java25 run. Verify its replacement in bounded fresh batches.
raise SystemExit(subprocess.run([sys.executable, str(work / 'validate_java25_batches.py')], cwd=work.parents[1]).returncode)
