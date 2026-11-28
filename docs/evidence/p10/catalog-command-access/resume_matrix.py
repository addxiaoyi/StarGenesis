from pathlib import Path
import json,subprocess,sys,time
work=Path(__file__).resolve().parent
end=time.monotonic()+1800
while True:
    result=subprocess.run([sys.executable,str(work/'matrix.py')],cwd=work.parents[1])
    if result.returncode!=2 or time.monotonic()>=end:raise SystemExit(result.returncode)
    pending=json.loads((work/'matrix.json').read_text())['pendingBatch']
    assert pending['notStarted'] and not (work/pending['label']/'result.json').exists()
    print(json.dumps(dict(resourceDeferral=True,pending=pending)),flush=True)
    time.sleep(5)
