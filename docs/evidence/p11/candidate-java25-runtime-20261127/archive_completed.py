from datetime import datetime, timezone
from pathlib import Path
import hashlib
import importlib.util
import json
import shutil
import sys
sys.dont_write_bytecode = True

WORK = Path(__file__).resolve().parent
REPO = WORK.parent.parent
DEST = REPO / 'docs/evidence/p11/candidate-java25-runtime-20261127'
assert not DEST.exists()
spec = importlib.util.spec_from_file_location('portable', WORK / 'portable_audit.py')
portable = importlib.util.module_from_spec(spec); spec.loader.exec_module(portable)
review = portable.review(WORK)
assert all(not Path('/proc', str(pid)).exists() for pid in review['recorded_processes'])
inputs = json.loads((WORK / 'inputs.json').read_text())
sha = lambda p: hashlib.sha256(p.read_bytes()).hexdigest()
assert sha(WORK / 'java25.jar') == inputs['plugin_sha256']
DEST.mkdir(parents=True)
for name in ['inputs.json', 'sequence.json', 'sequence-initial.json', 'observer-correction.json',
             'run.py', 'run-initial.py', 'server_smoke.py', 'review_factory_state.py',
             'portable_audit.py', 'archive_completed.py']:
    shutil.copy2(WORK / name, DEST / name)
for name in ['paper-create', 'paper-recover', 'folia-create', 'folia-recover']:
    shutil.copytree(WORK / name, DEST / name)
summary = {'phase': 'P11 Java 25 current candidate actual server console lifecycle',
           'checked_at': datetime.now(timezone.utc).isoformat(), **inputs,
           'production_code_changed': False, 'independent_review': review,
           'cleanup': {'all_recorded_processes_exited': True, 'pids': review['recorded_processes']},
           'files': [{'path': str(p.relative_to(REPO)), 'sha256': sha(p), 'bytes': p.stat().st_size}
                     for p in sorted(DEST.rglob('*')) if p.is_file()]}
DEST.with_suffix('.json').write_text(json.dumps(summary, indent=2) + '\n')
print(json.dumps({'manifest_files': len(summary['files']), 'check_flags': review['total_check_flags'],
                  'recorded_processes_exited': len(review['recorded_processes'])}))
