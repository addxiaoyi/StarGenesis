from datetime import datetime, timezone
from pathlib import Path
import hashlib, json, os, shutil, subprocess, sys, unittest
sys.dont_write_bytecode = True
root = Path(__file__).resolve().parents[2]
work = Path(__file__).resolve().parent
folder = work / 'script-units'; folder.mkdir()
temporary = folder / 'temporary'; temporary.mkdir()
os.environ['TEMP'] = os.environ['TMP'] = str(temporary)
import tempfile
tempfile.tempdir = str(temporary)
sys.path.insert(0, str(root / 'scripts'))
snapshot = lambda: {p.relative_to(root).as_posix(): hashlib.sha256(p.read_bytes()).hexdigest()
                   for p in (root / 'scripts').rglob('*') if p.is_file() and p.suffix in ('.py', '.cjs', '.java', '.json', '.gradle', '.patch')}
before = snapshot()
suite = unittest.defaultTestLoader.discover(str(root / 'scripts'), pattern='test_*.py')
def cases(suite):
    for item in suite:
        if isinstance(item, unittest.TestSuite): yield from cases(item)
        else: yield item.id()
names = list(cases(suite))
started = datetime.now(timezone.utc).isoformat()
with (folder / 'python.log').open('x', encoding='utf-8') as log:
    result = unittest.TextTestRunner(stream=log, verbosity=2).run(suite)
python = dict(passed=result.wasSuccessful(), tests=result.testsRun, errors=len(result.errors), failures=len(result.failures),
              skipped=len(result.skipped), cases=names, version=sys.version)
assert result.testsRun == len(names) and len(names) == len(set(names))
node = shutil.which('node'); assert node
node_tests = sorted(str(p) for p in (root / 'scripts').glob('test_*.cjs'))
env = os.environ.copy(); env['NODE_OPTIONS'] = '--max-old-space-size=128'
with (folder / 'node.log').open('x', encoding='utf-8') as log:
    completed = subprocess.run([node, '--test', '--test-concurrency=1', *node_tests], cwd=root, env=env, stdout=log, stderr=subprocess.STDOUT, timeout=180)
node_record = dict(passed=completed.returncode == 0, exitCode=completed.returncode, files=node_tests,
                   version=subprocess.check_output([node, '--version'], text=True).strip(), nodeOptions=env['NODE_OPTIONS'])
with (folder / 'boundaries.log').open('x', encoding='utf-8') as log:
    boundaries = subprocess.run([sys.executable, str(root / 'scripts/check_boundaries.py')], cwd=root, stdout=log, stderr=subprocess.STDOUT, timeout=60)
record = dict(passed=python['passed'] and not python['skipped'] and node_record['passed'] and boundaries.returncode == 0 and snapshot() == before,
    startedAt=started, endedAt=datetime.now(timezone.utc).isoformat(), python=python, node=node_record,
    boundariesExitCode=boundaries.returncode, sourceUnchanged=snapshot() == before, sourceSha256=before)
(folder / 'result.json').write_text(json.dumps(record, indent=2) + '\n')
print(json.dumps(dict(passed=record['passed'], python={k:v for k,v in python.items() if k not in ('cases', 'version')}, node=node_record, boundaries=boundaries.returncode)), flush=True)
raise SystemExit(0 if record['passed'] else 1)
