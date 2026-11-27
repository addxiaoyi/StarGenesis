"""Execute signing CLIs from the actual release-style asset directory."""
from datetime import datetime, timezone
from pathlib import Path
import hashlib
import json
import os
import shutil
import subprocess
import tempfile

WORK = Path(__file__).resolve().parent
DIST = WORK / 'java21/dist'
assert DIST.is_dir()
commands = []
now = lambda: datetime.now(timezone.utc).isoformat()
java = '/usr/lib/jvm/java-21-openjdk-amd64/bin/java'
env = dict(os.environ, SG_RELEASE_FIXTURE_PASSPHRASE='local release fixture encrypted key',
           JAVA_TOOL_OPTIONS='-Xmx192m -XX:ActiveProcessorCount=2')


def run(args, *, encoded=True, expected=0):
    record = {'command': args, 'started_at': now(), 'cwd': str(DIST)}
    process = subprocess.Popen(args, cwd=DIST, env=env, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
    output, error = process.communicate(timeout=30)
    record.update(pid=process.pid, exit_code=process.returncode, finished_at=now(), stdout=output, stderr=error)
    commands.append(record)
    assert process.returncode == expected, record
    return json.loads(output) if encoded else output


started = now()
public_fixtures = WORK / 'distribution-fixtures'
public_fixtures.mkdir()
with tempfile.TemporaryDirectory(prefix='sg-release-distribution-') as temporary:
    root = Path(temporary)
    key = root / 'author.pem'
    author = '00000000-0000-0000-0000-000000000001'
    public = run(['node', 'design_exchange.mjs', 'keygen', '--private-key', str(key),
                  '--passphrase-env', 'SG_RELEASE_FIXTURE_PASSPHRASE'])
    assert b'BEGIN ENCRYPTED PRIVATE KEY' in key.read_bytes()
    (public_fixtures / 'publisher.json').write_text(json.dumps({'author': author, 'publicKeyBase64': public['publicKeyBase64'], 'keyFingerprint': public['keyFingerprint']}, indent=2) + '\n')
    signatures = []
    for example in ['blueprint', 'program', 'protocol', 'contract', 'arena_ruleset', 'arena_ruleset-v2']:
        source = WORK / 'java21/stargenesis-design/src/main/resources/examples' / (example + '.json')
        artifact = root / (example + '.sgdesign')
        signed = run(['node', 'design_exchange.mjs', 'sign', '--java', java, '--validator-jar', 'StarGenesis.jar',
                      '--input', str(source), '--out', str(artifact), '--private-key', str(key),
                      '--passphrase-env', 'SG_RELEASE_FIXTURE_PASSPHRASE', '--author', author])
        verified = run(['node', 'design_exchange.mjs', 'verify', '--java', java, '--validator-jar', 'StarGenesis.jar',
                        '--input', str(artifact), '--author', author, '--fingerprint', public['keyFingerprint']])
        assert signed['valid'] and verified['valid']
        assert signed['artifactSha256'] == verified['artifactSha256'] == hashlib.sha256(artifact.read_bytes()).hexdigest()
        shutil.copy2(artifact, public_fixtures / artifact.name)
        signatures.append({'example': example, 'artifact_sha256': verified['artifactSha256']})
    signed = run(['node', 'arena_review_sign.mjs', 'sign', '--private-key', str(key),
                  '--passphrase-env', 'SG_RELEASE_FIXTURE_PASSPHRASE', '--hash', 'a' * 64,
                  '--reviewer', author, '--decision', 'approve'])
    (public_fixtures / 'review-signature.json').write_text(json.dumps(signed, indent=2) + '\n')
    verify_args = ['node', 'arena_review_sign.mjs', 'verify', '--public-key', public['publicKeyBase64'],
                   '--signature', signed['signatureBase64'], '--fingerprint', public['keyFingerprint'],
                   '--hash', 'a' * 64, '--reviewer', author, '--decision', 'approve']
    assert run(verify_args)['valid']
    changed = verify_args.copy(); changed[changed.index('--hash') + 1] = 'b' * 64
    assert not run(changed, expected=1)['valid']
    assert '--config' in run(['node', 'organization_signer.mjs', '--help'], encoded=False)
    # Loading the bundled module and its adjacent dependencies needs no private provisioning.
    loaded = run(['node', '--input-type=module', '-e',
                  "const m = await import('./organization_signer.mjs'); console.log(JSON.stringify({loaded:typeof m.startSigningService==='function'}))"])
    assert loaded['loaded']
result = {'passed': True, 'started_at': started, 'finished_at': now(), 'design_examples': signatures,
          'review_signature_verified': True, 'altered_review_rejected': True,
          'organization_signer_import_and_help': True, 'commands': commands,
          'scope': 'Executed bundled CLIs from the actual assembled dist, using an ephemeral synthetic encrypted key. '
                   'Organization mTLS tests were not repeated during packaging; prior source verification is referenced separately. No production credentials used.'}
with (WORK / 'distribution-exercise.json').open('x') as output:
    json.dump(result, output, indent=2); output.write('\n')
overlap = WORK.parent / 'durable-candidate-benchmarks-20261127/overlap/export-release-distribution-exercise-20261127.json'
with overlap.open('x') as output:
    json.dump({'started_at': started, 'finished_at': result['finished_at'],
               'check': 'Release distribution signing and Java validator CLI checks',
               'processes': [{'pid': r['pid'], 'exit_code': r['exit_code']} for r in commands]}, output, indent=2)
    output.write('\n')
print(json.dumps({'passed': True, 'design_examples': len(signatures), 'commands': len(commands)}, indent=2))
