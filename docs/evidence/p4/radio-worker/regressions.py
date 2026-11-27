from datetime import datetime, timezone
from pathlib import Path
import hashlib
import json
import os
import re
import subprocess
import sys

root = Path(__file__).resolve().parents[2]
output = Path(__file__).resolve().parent / 'script-regressions'
output.mkdir()
paths = sorted(path for path in (root / 'scripts').iterdir() if path.suffix in ('.py', '.cjs'))
hashes = {path.relative_to(root).as_posix(): hashlib.sha256(path.read_bytes()).hexdigest() for path in paths}
env = os.environ.copy()
env['PYTHONUTF8'] = '1'
env['NODE_OPTIONS'] = '--max-old-space-size=128'
result = {'passed': False, 'startedAt': datetime.now(timezone.utc).isoformat(), 'sourceHashes': hashes, 'runs': []}
commands = {
    'python': [sys.executable, '-m', 'unittest', 'discover', '-s', 'scripts', '-p', 'test_*.py', '-v'],
    'node': ['C:/Program Files/nodejs/node.exe', '--test', *[str(path) for path in (root / 'scripts').glob('test_*.cjs')]],
}
for name, command in commands.items():
    log = output / (name + '.log')
    with log.open('xb') as stream:
        completed = subprocess.run(command, cwd=root, env=env, stdout=stream, stderr=subprocess.STDOUT)
    text = log.read_text(encoding='utf-8')
    match = re.search(r'Ran (\d+) tests', text) if name == 'python' else re.search(r'# tests (\d+)', text)
    count = int(match[1]) if match else 0
    result['runs'].append({'name': name, 'command': command, 'exitCode': completed.returncode,
                          'tests': count, 'passed': completed.returncode == 0 and count > 0})
    print(json.dumps(result['runs'][-1]), flush=True)
result['sourceUnchanged'] = all(hashlib.sha256((root / name).read_bytes()).hexdigest() == value for name, value in hashes.items())
result['passed'] = result['sourceUnchanged'] and all(run['passed'] for run in result['runs'])
result['endedAt'] = datetime.now(timezone.utc).isoformat()
(output / 'result.json').write_text(json.dumps(result, indent=2) + '\n')
raise SystemExit(0 if result['passed'] else 1)
