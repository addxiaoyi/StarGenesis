from pathlib import Path
import json
import subprocess
import sys
import time

work=Path(__file__).resolve().parent
deadline=time.monotonic()+1800
while True:
    result=subprocess.run([sys.executable,str(work/'run_final.py'),*sys.argv[1:]],cwd=work.parents[1])
    if result.returncode!=2 or time.monotonic()>=deadline:raise SystemExit(result.returncode)
    print(json.dumps(dict(resourceDeferral=True,args=sys.argv[1:])),flush=True)
    time.sleep(5)
