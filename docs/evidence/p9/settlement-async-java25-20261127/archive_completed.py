"""Archive only the completed Java 25 runtime supplement and its frozen inputs."""
from pathlib import Path
import hashlib
import json
import re
import shutil
import time

work = Path(__file__).resolve().parent
repo = work.parents[1]
dest = repo / 'docs/evidence/p9/settlement-async-java25-20261127'
assert not dest.exists() and not dest.with_suffix('.json').exists()
plan = json.loads((work / 'plan.json').read_text())
pids = set()
for name in plan['tasks']:
    worker = json.loads((work / (name + '-worker.json')).read_text())
    assert worker['exit_code'] == 0 and worker['finished_at']
    raw = json.loads((work / 'review' / name / 'result.json').read_text())
    assert raw['passed'] and raw['lifecycle'] == 'completed'
    pids.update([worker['coordinator_pid'], worker['worker_pid']])
    pids.update(life['pid'] for life in raw['lifecycles'])
observed = {'observed_at': time.time(), 'processes': [
    {'pid': pid, 'present_at_observation': Path('/proc', str(pid)).exists()} for pid in sorted(pids)]}
assert all(not row['present_at_observation'] for row in observed['processes'])
(work / 'owned-processes.json').write_text(json.dumps(observed, indent=2) + '\n')
dest.mkdir(parents=True)
paths = [p for tree in ['source', 'review'] for p in (work / tree).rglob('*') if p.is_file()]
paths += [p for p in work.iterdir() if p.is_file() and p.suffix in ['.json', '.log', '.py', '.mjs', '.txt']]
for path in paths:
    assert not path.is_symlink()
    assert not re.search(rb'-----BEGIN (?:RSA |EC |ENCRYPTED )?PRIVATE KEY-----\r?\n[A-Za-z0-9+/=\r\n]+-----END ', path.read_bytes())
    target = dest / path.relative_to(work)
    target.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(path, target)
record = {'source_commit': plan['source_commit'], 'archive_directory': dest.name,
          'created_at': time.time(), 'plugin_sha256': plan['plugin_sha256'], 'sdk_sha256': plan['sdk_sha256'],
          'scope': plan['scope'],
          'files': {str(p.relative_to(dest)): hashlib.sha256(p.read_bytes()).hexdigest()
                    for p in sorted(dest.rglob('*')) if p.is_file()}}
record['file_count'] = len(record['files'])
dest.with_suffix('.json').write_text(json.dumps(record, indent=2) + '\n')
print(json.dumps({'files': record['file_count'], 'observed_exited_pids': len(pids)}))
