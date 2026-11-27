from pathlib import Path
import json
import subprocess
import sys
import time

work=Path(__file__).resolve().parent
for version in ('21','25'):
    label='full-21b' if version=='21' else 'full-25'
    if (work/label/'result.json').is_file():
        assert json.loads((work/label/'result.json').read_text())['passed']
        continue
    deadline=time.monotonic()+180
    while True:
        result=subprocess.run([sys.executable,str(work/'validate.py'),'--label',label,'--jdk',version,'--full'],capture_output=True,text=True)
        if result.returncode==0:
            print(result.stdout,end='',flush=True)
            break
        if result.returncode!=2:
            print(result.stdout,end='',flush=True)
            print(result.stderr,end='',file=sys.stderr,flush=True)
            raise SystemExit(result.returncode)
        if time.monotonic()>=deadline:
            print('No safe test slot for '+label,flush=True)
            raise SystemExit(2)
        time.sleep(5)
