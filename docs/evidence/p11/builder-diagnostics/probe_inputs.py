"""Compare the old/new input selection against this checkout without building."""
import hashlib
import importlib.util
import json
from pathlib import Path
import sys
import tempfile

root = Path(__file__).resolve().parents[2]
work = Path(__file__).resolve().parent
sys.path.insert(0, str(root / 'scripts'))
import build_release_candidate as current

spec = importlib.util.spec_from_file_location('previous_builder', work / 'builder-before.py')
previous = importlib.util.module_from_spec(spec)
spec.loader.exec_module(previous)
diagnostics = ('stargenesis-paper/hs_err_pid23208.log', 'stargenesis-sim/hs_err_pid18784.log')
before_diagnostics = {name: current.sha256(root / name) for name in diagnostics}
results = []
for profiles in [(), *((name,) for name in current.PROFILES), tuple(current.PROFILES)]:
    with tempfile.TemporaryDirectory(prefix='sg-input-probe-') as temporary:
        folder = Path(temporary)
        old_copy, new_copy = folder / 'before', folder / 'after'
        previous.copy_build_inputs(root, old_copy, profiles)
        current.copy_build_inputs(root, new_copy, profiles)
        hashes = lambda path: {p.relative_to(path).as_posix(): current.sha256(p)
                               for p in sorted(path.rglob('*')) if p.is_file()}
        old_hashes, new_hashes = hashes(old_copy), hashes(new_copy)
        removed = sorted(old_hashes.keys() - new_hashes.keys())
        added = sorted(new_hashes.keys() - old_hashes.keys())
        changed = sorted(name for name in new_hashes.keys() & old_hashes.keys()
                         if old_hashes[name] != new_hashes[name])
        assert removed == list(diagnostics), removed
        assert not added and not changed, (added, changed)
        assert new_hashes == current.build_input_hashes(root, profiles)
        current.verify_build_inputs(new_copy, profiles, new_hashes)
        results.append({'profiles': list(profiles), 'previousCount': len(old_hashes),
                        'currentCount': len(new_hashes), 'removed': removed,
                        'added': added, 'changed': changed,
                        'sourceTreeSha256': current.tree_sha256(new_copy),
                        'inputs': new_hashes})
        print(json.dumps({key: value for key, value in results[-1].items() if key != 'inputs'}), flush=True)
assert before_diagnostics == {name: current.sha256(root / name) for name in diagnostics}
record = {'scope': 'Input copying/hashing only; no dependency preparation, Maven, candidate or acceptance.',
          'historicalDiagnosticHashesUnchanged': before_diagnostics, 'configurations': results,
          'driverSha256': current.sha256(root / 'scripts/build_release_candidate.py')}
(work / 'input-probe.json').write_text(json.dumps(record, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
