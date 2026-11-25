from pathlib import Path
import datetime, hashlib, json, os, re, subprocess

root = Path('/home/add/stargenesis')
out = root / '.work/signer-special-files-20261125'
statepath = out / 'verification.json'
assert not statepath.exists()
freeze = json.loads((out / 'source-freeze.json').read_text())
sha = lambda path: hashlib.sha256(Path(path).read_bytes()).hexdigest()
state = {'lifecycle': 'running', 'worker_pid': os.getpid(), 'source_sha256': freeze['source_sha256'],
         'started_at': datetime.datetime.now(datetime.timezone.utc).isoformat(), 'runs': []}

def save():
    temp = statepath.with_suffix('.tmp')
    temp.write_text(json.dumps(state, indent=2) + '\n')
    temp.replace(statepath)

independent = ['scripts/server_benchmark.test.mjs', 'scripts/protocol_proxy_smoke_helpers.test.mjs',
               'scripts/arena_review_sign.test.mjs', 'scripts/design_exchange.test.mjs']
checks = [('node', None, None, independent, 50),
          ('java21-signing', 21, '/usr/lib/jvm/java-21-openjdk-amd64/bin/java',
           ['scripts/design_exchange_interop.test.mjs', 'scripts/organization_signer.test.mjs'], 44),
          ('java25-signing', 25, '/opt/java/zulu25/bin/java',
           ['scripts/design_exchange_interop.test.mjs', 'scripts/organization_signer.test.mjs'], 44)]
save()
try:
    for name, jdk, java, tests, expected in checks:
        assert all(sha(root / name) == digest for name, digest in freeze['source_sha256'].items())
        env = os.environ.copy()
        row = {'name': name, 'command': ['node', '--test', *tests]}
        if jdk:
            jar = root / f'.work/review-storage-paths-java{jdk}.jar'
            env.update(SGDESIGN_JAVA=java, SGDESIGN_VALIDATOR_JAR=str(jar))
            row.update(jdk=jdk, java=java, validator_sha256=sha(jar))
        state['runs'].append(row)
        save()
        logpath = out / f'{name}.log'
        with logpath.open('x') as log:
            proc = subprocess.Popen(row['command'], cwd=root, env=env, stdout=log, stderr=subprocess.STDOUT)
            row['worker_pid'] = proc.pid
            save()
            row['exit_code'] = proc.wait()
        log = logpath.read_text()
        counts = {key: int(re.search(r'^# ' + key + r' (\d+)\s*$', log, re.M)[1])
                  for key in ['tests', 'pass', 'fail', 'skipped', 'cancelled']}
        assert row['exit_code'] == 0 and counts == dict(tests=expected, **{'pass': expected}, fail=0, skipped=0, cancelled=0), counts
        row.update(counts=counts, log_sha256=sha(logpath))
        save()
    assert all(sha(root / name) == digest for name, digest in freeze['source_sha256'].items())
    state.update(lifecycle='completed', passed=True)
except BaseException as error:
    state.update(lifecycle='failed', passed=False, error=repr(error))
    raise
finally:
    state['finished_at'] = datetime.datetime.now(datetime.timezone.utc).isoformat()
    save()
