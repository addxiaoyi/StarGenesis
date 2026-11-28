from pathlib import Path
import hashlib
import json
import shutil
import sys
import zipfile

root = Path(__file__).resolve().parents[2]
work = Path(__file__).resolve().parent
sys.path.insert(0, str(root / 'scripts'))
import build_release_candidate as builder

def read(path): return json.loads(path.read_text(encoding='utf-8'))
def sha(path): return hashlib.sha256(path.read_bytes()).hexdigest()
runtime = read(work / 'runtime-25.json'); old = Path(runtime['source'])
inputs = runtime['sourceInputs']
assert builder.build_input_hashes(root) == inputs == builder.build_input_hashes(old)
assert all(sha(old / name) == digest for name, digest in runtime['compiledOutputs'].items())
diagnostics = {path.relative_to(old).as_posix(): dict(sha256=sha(path), bytes=path.stat().st_size)
               for directory in (old, *(old / module for module in builder.selected_modules(())))
               for path in directory.iterdir() if builder.JVM_DIAGNOSTIC_NAME.fullmatch(path.name) and path.is_file()}
assert set(diagnostics) == {'stargenesis-paper/hs_err_pid' + pid + suffix for pid in ('17376','27628') for suffix in ('.log','.mdmp')}
with zipfile.ZipFile(work / 'incomplete-diagnostics.zip', 'x', zipfile.ZIP_DEFLATED) as archive:
    for name in diagnostics: archive.write(old / name, name)
(work / 'incomplete-diagnostics.json').write_text(json.dumps(diagnostics,indent=2)+'\n',encoding='utf-8')
source = work / 'retry-source-25'
source.mkdir(exist_ok=False)
for name, digest in inputs.items():
    target = source / name; target.parent.mkdir(parents=True,exist_ok=True)
    assert sha(root / name) == digest
    shutil.copy2(root / name, target)
with zipfile.ZipFile(work / 'compiled-25.zip') as archive:
    assert set(archive.namelist()) == set(runtime['compiledOutputs'])
    for name, digest in runtime['compiledOutputs'].items():
        data = archive.read(name); assert hashlib.sha256(data).hexdigest() == digest
        target = source / name; target.parent.mkdir(parents=True,exist_ok=True); target.write_bytes(data)
for module in builder.selected_modules(()):
    for leaf in ('classes','test-classes'): (source / module / 'target' / leaf).mkdir(parents=True,exist_ok=True)
builder.verify_build_inputs(source, (), inputs)
runtime['source'] = str(source)
runtime['classpath'] = [str(source / Path(name).relative_to(old)) if Path(name).is_relative_to(old) else name for name in runtime['classpath']]
runtime['relocation'] = dict(originalSource=str(old),originalRuntimeSha256=sha(work/'runtime-25.json'),
    reason='Original test cwd contains preserved child-JVM native-memory diagnostics from incomplete operations run.',
    source='Exact365 current input bytes',compiled='Exact699 files extracted from already captured JDK25 compiled archive;no recompilation',
    diagnosticsManifestSha256=sha(work/'incomplete-diagnostics.json'))
(work / 'runtime-25-retry.json').write_text(json.dumps(runtime,indent=2)+'\n',encoding='utf-8')
print(json.dumps(dict(source=str(source),sourceInputs=len(inputs),compiledFiles=len(runtime['compiledOutputs']),preservedDiagnostics=diagnostics)))
