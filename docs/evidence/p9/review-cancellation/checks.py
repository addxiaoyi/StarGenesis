from pathlib import Path
import hashlib
import json
import subprocess
import sys

root = Path(__file__).resolve().parents[2]
work = Path(__file__).resolve().parent
sys.path.insert(0, str(root / 'scripts'))
import build_release_candidate as builder

base = subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=root, text=True).strip()
assert base == '1594e672456291c88692a01b3c4712d8f1a51912'
(work / 'base.json').write_text(json.dumps({'baseCommit': base}, indent=2) + '\n')
parent = json.loads((root / 'docs/evidence/p9/review-entry/final-21/source-hashes.json').read_text())
inputs = builder.build_input_hashes(root)
changes = {n: digest for n, digest in inputs.items() if parent.get(n) != digest}
assert len(inputs) == 327 and len(changes) == 6 and parent.keys() < inputs.keys()
checks = []
for index, cmd in enumerate(([sys.executable, 'scripts/check_boundaries.py'], ['git', 'diff', '--check'])):
    result = subprocess.run(cmd, cwd=root, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    (work / f'check-{index}.log').write_bytes(result.stdout)
    checks.append(dict(command=cmd, exitCode=result.returncode))
record = dict(checks=checks, sourceSha256=changes)
(work / 'checks.json').write_text(json.dumps(record, indent=2) + '\n')
assert all(row['exitCode'] == 0 for row in checks)
print(json.dumps(record, indent=2))
