from pathlib import Path
import argparse, datetime, hashlib, json, os, shutil, signal, subprocess, tempfile, time

parser = argparse.ArgumentParser()
parser.add_argument('source_directory')
parser.add_argument('mode', choices=['baseline', 'fixed'])
args = parser.parse_args()
source = Path(args.source_directory).resolve()
assert os.name == 'posix'
reports = []
with tempfile.TemporaryDirectory(prefix='sg-special-file-probe-') as temporary:
    root = Path(temporary)
    pipe = root / 'input'; os.mkfifo(pipe, 0o600)
    audit = root / 'audit'; audit.mkdir(mode=0o700)
    receipt = audit / (hashlib.sha256(('1' * 64 + '\n00000000-0000-0000-0000-000000000001').encode()).hexdigest() + '.receipt')
    os.mkfifo(receipt, 0o600)
    runs = [
        ('bounded-file-read', ['node', '--input-type=module', '-e',
           'import {readBoundedFile} from ' + json.dumps((source / 'design_exchange.mjs').as_uri()) +
           ';readBoundedFile(process.argv[1],1024,true)', str(pipe)]),
        ('signer-configuration', ['node', str(source / 'organization_signer.mjs'), '--config', str(pipe)]),
        ('offline-audit-receipt', ['node', str(source / 'organization_signer.mjs'), '--audit-directory', str(audit),
                                  '--expected-head', '0' * 64, '--expected-records', '0'])]
    for name, command in runs:
        started = time.monotonic()
        child = subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        timed_out = False
        try:
            stdout, stderr = child.communicate(timeout=2)
        except subprocess.TimeoutExpired:
            timed_out = True
            child.kill()
            stdout, stderr = child.communicate(timeout=5)
        row = {'scenario': name, 'pid': child.pid, 'timeout_seconds': 2, 'timed_out': timed_out,
               'elapsed_seconds': time.monotonic() - started, 'exit_code': child.returncode,
               'stdout': stdout.decode(), 'stderr': stderr.decode(), 'owned_process_exited': child.poll() is not None}
        if args.mode == 'baseline':
            assert timed_out and child.returncode == -signal.SIGKILL, row
        else:
            assert not timed_out and child.returncode == 1 and 'regular file' in row['stderr'], row
        assert pipe.is_fifo() and receipt.is_fifo()
        reports.append(row)
print(json.dumps({'mode': args.mode, 'created_at': datetime.datetime.now(datetime.timezone.utc).isoformat(),
                  'source_sha256': {p.name: hashlib.sha256(p.read_bytes()).hexdigest() for p in source.glob('*.mjs')},
                  'scenarios': reports, 'temporary_fixtures_removed': not root.exists()}, indent=2))
