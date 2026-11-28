from pathlib import Path
from datetime import datetime, timezone
import hashlib, json, sys

work = Path(__file__).resolve().parent
root = work.parents[1]
sys.path.insert(0, str(root / 'scripts'))
import build_release_candidate as builder

read = lambda p: json.loads(p.read_text(encoding='utf-8-sig'))
sha = lambda p: hashlib.sha256(p.read_bytes()).hexdigest()
folder = work / 'java25-operations'
result = read(folder / 'result.json')
runtime = read(work / 'runtime-25.json')
assert result['incomplete'] and result['exitCode'] == 1 and not result['passed']
assert result['resourceGuard']['aborted'] and result['resourceGuard']['stopExitCode'] == 0
assert result['resourceGuard']['minimumPhysicalMiB'] == 382
assert not list((folder / 'raw-reports').glob('TEST-*.xml'))
assert read(folder / 'source-hashes.json') == runtime['sourceInputs'] == builder.build_input_hashes(root, tuple(builder.PROFILES))
assert result['compiledRuntimeSha256'] == sha(work / 'runtime-25.json')
assert all(sha(Path(runtime['source']) / n) == h for n, h in runtime['compiledOutputs'].items())
assert all(sha(Path(n)) == h for n, h in runtime['dependencySha256'].items())
files = {p.relative_to(folder).as_posix(): dict(bytes=p.stat().st_size, sha256=sha(p))
         for p in sorted(folder.rglob('*')) if p.is_file()}
record = dict(attempt='java25-operations', recordedAt=datetime.now(timezone.utc).isoformat(),
              resultSha256=sha(folder / 'result.json'), files=files, rawXmlFiles=0,
              totalBytes=sum(v['bytes'] for v in files.values()), sourceUnchanged=True,
              compiledOutputsUnchanged=True, dependenciesUnchanged=True,
              reason='Owned test process tree stopped at382MiB physical memory against384MiB guard;no complete test report. Preserve the attempt and retry only this batch in a new directory. Other jobs were not modified;no attribution of total memory use.')
with (work / 'interrupted-operations.json').open('x', encoding='utf-8') as stream:
    json.dump(record, stream, indent=2); stream.write('\n')
print(json.dumps({k:v for k,v in record.items() if k != 'files'}))
