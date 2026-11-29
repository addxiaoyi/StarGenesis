from datetime import datetime, timezone
from pathlib import Path
import hashlib, json, shutil, subprocess, zipfile

root = Path(__file__).resolve().parents[2]
work = Path(__file__).resolve().parent
out = root / 'docs/evidence/p11/rc6-runner-hardening'
out.mkdir()
read = lambda path: json.loads(path.read_text(encoding='utf-8-sig'))
sha = lambda data: hashlib.sha256(data).hexdigest()
write = lambda path, value: path.write_text(json.dumps(value, indent=2) + '\n', encoding='utf-8')
base = read(work / 'base.json')
assert subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=root, text=True).strip() == base['commit']
with zipfile.ZipFile(out / 'before.zip', 'x', zipfile.ZIP_DEFLATED) as archive:
    for name, digest in base['sourceHashes'].items():
        data = (work / Path(name).name).read_bytes()
        assert sha(data) == digest
        archive.writestr(name, data)
names = ['.work/rc6-build/' + name for name in ('safety.py', 'run_candidate.py', 'verify_candidate.py', 'test-expectation.json')]
names += ['.work/rc6-runner-hardening/test_safety.py', '.work/rc6-runner-hardening/record.py']
hashes = {}
with zipfile.ZipFile(out / 'after.zip', 'x', zipfile.ZIP_DEFLATED) as archive:
    for name in names:
        data = (root / name).read_bytes()
        hashes[name] = sha(data); archive.writestr(name, data)
for name in ('base.json', 'first.log', 'final.log', 'final.json', 'real-validation.json', 'archive.py'):
    shutil.copyfile(work / name, out / name)
shutil.copyfile(work / 'verify_archive.py', out / 'verify.py')
(out / '.gitattributes').write_text('* -text -whitespace\n', encoding='utf-8')
write(out / 'source-hashes.json', hashes)
write(out / 'summary.json', dict(recordedAt=datetime.now(timezone.utc).isoformat(), baseCommit=base['commit'],
    change='Harden deferred local RC6 orchestration: derive report baseline, bind source inputs, guard owned build process and preserve aborted attempt evidence.',
    tests=18, failures=0, errors=0, skipped=0, firstRun=dict(tests=17, passed=True, note='Before adding source changes during admission wait case.'),
    pythonReactorTestsUnchanged=102, localTestsSeparateFromCi=True,
    expectation=dict(tests=1568, classes=134, buildInputs=405, derivedFrom='docs/evidence/p11/builder-test-coverage/real-report-validation.json'),
    guard=dict(admission=dict(minimumPhysicalAndCommitMiB=1400, minimumDiskMiB=2048, otherJava=0, stableSamples=3, sampleSeconds=5, waitSeconds=300),
        runtime=dict(minimumPhysicalAndCommitMiB=384, minimumDiskMiB=256, maximumSeconds=3600, sampleSeconds=0.25, termination='Only own Popen PID and descendants via taskkill /PID /T /F; never all java processes.'),
        jvmStackKiB=512),
    actualChecks=['18 unit methods: mocked memory/disk/time/process failures; actual lightweight Python child success.',
        'Windows memory/commit/disk and java process enumeration read successfully without admission wait or process termination.',
        'Exact prior JDK21/25 reports rechecked using current source inventory and case identities. No new Java execution.'],
    reproduction='Restore after.zip paths to an isolated checkout of baseCommit; run python -B -m unittest discover -s .work/rc6-runner-hardening -p test_safety.py. Do not invoke run_candidate.py or verify_candidate.py as unit tests.',
    limits=['Local .work helpers are archived here and not part of formal scripts directory or CI.',
        'Source expectation is deliberately pinned. Later Java/source changes must refresh evidence and binding before builds can start; do not just edit counts.',
        'Report checks accept standard Surefire naming and normalize trailing empty method parentheses from the prior console reports.',
        'Resource polling is not resource reservation, workload sizing or a guarantee against OOM; operating system termination failure remains an error.',
        'Original run_probes.py is unchanged and still needs separate guard integration before future candidate signature/process probes.',
        'No Maven, Java, candidate, server, real provider, signing, acceptance or push occurred.'],
    acceptance='deferred', push=False))
write(out / 'manifest.json', {path.relative_to(out).as_posix(): dict(bytes=path.stat().st_size, sha256=sha(path.read_bytes()))
                            for path in sorted(out.rglob('*')) if path.is_file()})
print(json.dumps(dict(evidence=out.relative_to(root).as_posix(), tests=18, sourceFiles=len(hashes))))
