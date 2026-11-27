from pathlib import Path
import json
import shutil
import subprocess
import sys
import time

work = Path(__file__).resolve().parent
for name in sys.argv[1:]:
    source, target = work / name, work / 'review/room' / name
    raw = json.loads((work / (name + '.json')).read_text())
    assert raw['passed'] and raw['lifecycle'] == 'completed'
    target.mkdir(parents=True, exist_ok=False)
    def copy(path, relative):
        out = target / relative
        out.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(path, out)
    copy(work / (name + '.json'), 'result.json')
    for path in ['server.log', 'commands.log', 'server.properties', 'ops.json', 'plugins/StarGenesis/config.yml']:
        copy(source / path, path)
    for path in (source / 'room-checkpoints').glob('*.match'):
        copy(path, path.relative_to(source))
    files = list((source / 'plugins/StarGenesis/arena-matches').glob('*.match'))
    assert not files
    (target / 'final-directory.json').write_text(json.dumps({'room_files': [], 'observed_at': time.time()}, indent=2) + '\n')
    with (work / (name + '-review.log')).open('x') as out:
        result = subprocess.run(['python3', '-B', str(work / 'review/room/review_room_run.py'), str(target),
            '--output', str(work / (name + '-independent-review.json'))], stdout=out, stderr=subprocess.STDOUT)
    print(name, 'review', result.returncode)
    if result.returncode:
        print((work / (name + '-review.log')).read_text())
        sys.exit(result.returncode)
