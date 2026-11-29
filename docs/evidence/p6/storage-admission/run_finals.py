from pathlib import Path
import json, subprocess, sys

work = Path(__file__).resolve().parent
selection = json.loads((work / 'selection.json').read_text())
for jdk in ('21', '25'):
    label = 'final-' + jdk
    result = work / label / 'result.json'
    if result.exists():
        previous = json.loads(result.read_text())
        assert previous['passed'] and previous['exitCode'] == 0, 'Preserve started unsuccessful run: ' + label
        print(json.dumps(dict(reusedCompletedBatch=label, tests=previous['tests'])), flush=True)
        continue
    command = [sys.executable, str(work / 'wait_run.py'), '--label', label, '--jdk', jdk,
               '--expected-inputs', str(selection['sourceInputs']), '--test', ','.join(selection['classes'])]
    completed = subprocess.run(command, cwd=work.parents[1])
    if completed.returncode: raise SystemExit(completed.returncode)
print(json.dumps(dict(passed=True, finalJdks=['21', '25'])), flush=True)
