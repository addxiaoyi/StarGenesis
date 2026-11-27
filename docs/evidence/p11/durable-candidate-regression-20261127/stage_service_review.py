"""Prepare an inspectable subset of runtime files without keys, worlds or dependencies."""
from pathlib import Path
from datetime import datetime, timezone
import hashlib
import json
import shutil
import sys

WORK = Path(__file__).resolve().parent
plan = json.loads((WORK / 'plan.json').read_text())


def copy(source, target):
    target.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(source, target)


for task in sys.argv[1:]:
    mode, kind, attempt = task.split('-')
    raw = json.loads((WORK / (task + '.json')).read_text())
    assert raw['lifecycle'] == 'completed' and raw['passed']
    target = WORK / 'review/services' / task
    target.mkdir(parents=True, exist_ok=False)
    copy(WORK / (task + '.json'), target / 'result.json')
    source = WORK / task
    for name in ['server.log', 'commands.log', 'fixture-build.log', 'server.properties', 'ops.json',
                 'plugins/StarGenesis/config.yml']:
        if (source / name).is_file():
            copy(source / name, target / name)
    for name, suffix in [('checkpoints', '*'), ('plugins/StarGenesis/settlement-sagas', '*.saga'),
                         ('plugins/StarGenesis/settlement-recovery', '*.review')]:
        if (source / name).is_dir():
            for path in sorted((source / name).glob(suffix)):
                assert path.is_file() and not path.is_symlink()
                copy(path, target / path.relative_to(source))
    if mode == 'ecology':
        folder = source / 'plugins/StarGenesis/ecology-groups'
        assert folder.is_dir() and not list(folder.iterdir())
        (target / 'plugins/StarGenesis/ecology-groups').mkdir()
        (target / 'plugins/StarGenesis/ecology-groups/.observed-empty.json').write_text(json.dumps({
            'original_directory': str(folder), 'observed_entries': [],
            'observed_at': datetime.now(timezone.utc).isoformat()}, indent=2) + '\n')
    source_manifest = {str(path.relative_to(source)): hashlib.sha256(path.read_bytes()).hexdigest()
                       for path in source.glob('plugins/StarGenesis/**/*')
                       if path.is_file() and path.suffix in ['.saga', '.review', '.eco']}
    (target / 'persisted-file-inventory.json').write_text(json.dumps(source_manifest, indent=2) + '\n')
    print(task, 'staged')
