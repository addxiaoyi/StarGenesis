import datetime
import hashlib
import json
import shutil
import subprocess
import tarfile
from pathlib import Path
from run import ROOT, WORK

sha = lambda value: hashlib.sha256(value).hexdigest()
frozen = json.loads((WORK/'source-hashes.json').read_text())
assert all(sha((ROOT/name).read_bytes()) == digest for name, digest in frozen.items())
artifacts = json.loads((WORK/'artifacts.json').read_text())
assert sha((ROOT/'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar').read_bytes()) == artifacts['java21']
assert json.loads((WORK/'corrected-audit.log').read_text())['passed']
dest = ROOT/'docs/evidence/p11/peer-response-binding-20261129'
dest.mkdir()
for path in sorted(WORK.iterdir()):
    if path.is_file() and path.suffix != '.jar' and not path.name.startswith(('archive-', 'portable-')) and path.name != 'archive.log':
        shutil.copyfile(path, dest/path.name)
for name in ['baseline-reproduction', 'first-audit']:
    shutil.copytree(WORK/name, dest/name)
for label in ['java21', 'java25']:
    (dest/label).mkdir()
    for name in ['build.json', 'reports.tar.gz']:
        shutil.copyfile(WORK/label/name, dest/label/name)
scripts = sorted(path for path in (ROOT/'scripts').rglob('*') if path.is_file()
                 and not any(part in ['__pycache__', 'node_modules'] for part in path.parts))
script_hashes = {}
with tarfile.open(dest/'scripts.tar.gz', 'w:gz') as archive:
    for path in scripts:
        assert not path.is_symlink()
        name = str(path.relative_to(ROOT)); script_hashes[name] = sha(path.read_bytes())
        archive.add(path, arcname=name)
(dest/'script-hashes.json').write_text(json.dumps(script_hashes, indent=2)+'\n')
patch = subprocess.check_output(['git', 'diff', '--binary', '--', 'scripts', 'stargenesis-paper'], cwd=ROOT)
untracked = subprocess.check_output(['git', 'ls-files', '--others', '--exclude-standard', '--', 'scripts', 'stargenesis-paper'], cwd=ROOT).decode().splitlines()
for name in untracked:
    diff = subprocess.run(['git', 'diff', '--no-index', '--binary', '--', '/dev/null', name], cwd=ROOT, stdout=subprocess.PIPE)
    assert diff.returncode == 1
    patch += diff.stdout
(dest/'implementation.patch').write_bytes(patch)

processes = []
for path in sorted(WORK.glob('*-command.json')):
    if path.name.startswith(('archive-', 'portable-')): continue
    info = json.loads(path.read_text())
    assert 'exit_code' in info and not Path('/proc', str(info['pid'])).exists(), path
    processes.append(dict(pid=info['pid'], record=path.name, exit_code=info['exit_code'], exited=True))
runtime_files = {}
for result_path in sorted(WORK.glob('*-runtime.json')):
    label = result_path.stem
    result = json.loads(result_path.read_text())
    files = list((WORK/label).glob('*.log'))
    for folder in ['peer-binding-snapshots', 'cluster-checkpoints']:
        files += [path for path in (WORK/label/folder).glob('*') if path.is_file()]
    if label == 'paper-cluster-runtime':
        files += list((WORK/(label+'-etcd')).glob('*.log'))
        for member in result['cluster_cleanup']['closed']:
            assert not Path('/proc', str(member['pid'])).exists()
            processes.append(dict(pid=member['pid'], record=result_path.name+'/cluster_cleanup',
                                  exit_code=member['exit_code'], exited=True))
    for path in sorted(files):
        assert not path.is_symlink()
        relative = path.relative_to(WORK)
        destination = dest/relative; destination.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(path, destination)
        runtime_files[str(relative)] = dict(bytes=path.stat().st_size, sha256=sha(path.read_bytes()))
    for server in [*result['servers'].values(), *result['intentional_restarts']]:
        assert not Path('/proc', str(server['pid'])).exists()
        processes.append(dict(pid=server['pid'], record=result_path.name+'/'+server['log_file'],
                              exit_code=server['exit_code'], signal=server['signal'], exited=True))
(dest/'runtime-files.json').write_text(json.dumps(runtime_files, indent=2)+'\n')
(dest/'processes.json').write_text(json.dumps(processes, indent=2)+'\n')
manifest = {str(path.relative_to(dest)): sha(path.read_bytes()) for path in sorted(dest.rglob('*')) if path.is_file()}
(dest/'manifest.json').write_text(json.dumps(manifest, indent=2)+'\n')
report = dict(batch='peer-response-binding-20261129', created_utc=datetime.datetime.now(datetime.timezone.utc).isoformat(),
              directory=str(dest.relative_to(ROOT)), baseline=json.loads((WORK/'plan.json').read_text())['baseline'],
              files=len(manifest), source_files=len(frozen), script_files=len(script_hashes), runtime_files=len(runtime_files),
              manifest_sha256=sha((dest/'manifest.json').read_bytes()), artifacts=artifacts,
              tests_per_jdk=1564, suites_per_jdk=151, new_runtime_checks=133,
              baseline_failed_unit_reproductions=2, baseline_runtime_expected_failed_checks=6,
              snapshots_independently_decoded=20, runtime_packets_hmac_verified=36,
              packaged_bound_responses_independently_verified=128,
              recorded_processes_exited=len(processes), owned_service_jvms=30,
              preserved_failures=['baseline-reproduction', 'baseline-factory-runtime', 'baseline-arena-runtime', 'full-audit'],
              compatibility='All participating factory/arena relay backends require a coordinated upgrade; legacy unbound responses never acknowledge pending requests. Request and checkpoint formats remain unchanged.',
              scope='Functional request/response binding and bounded lossless Unicode validation. Automated offline clients on a shared host; no new performance, default-heap, 30-minute, human, organization, hardware or release acceptance. P9 production atomic API/adapter/authorization remains unavailable; real settlement is disabled.')
dest.with_suffix('.json').write_text(json.dumps(report, indent=2)+'\n')
print(json.dumps(report, indent=2))
