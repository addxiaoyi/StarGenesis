#!/usr/bin/env python3
"""Compare menu item factories and measure warmed allocation on disposable Paper/Folia."""
import argparse
import hashlib
import json
from pathlib import Path
import shutil
import socket
import subprocess
import threading
import time


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--kind', choices=['paper', 'folia'], required=True)
    parser.add_argument('--mode', choices=['prototype', 'current'], required=True)
    for name in ['java', 'server-jar', 'plugin-jar', 'runtime-directory', 'directory', 'eula', 'result']:
        parser.add_argument('--' + name, type=Path, required=True)
    parser.add_argument('--fixture-directory', type=Path, default=Path(__file__).resolve().parent / 'fixtures/menu-items')
    args = parser.parse_args()
    sha = lambda path: hashlib.sha256(path.read_bytes()).hexdigest()
    directory = args.directory.resolve()
    if directory.exists() and any(directory.iterdir()):
        raise ValueError('Use a fresh empty server directory')
    if 'eula=true' not in args.eula.read_text().splitlines():
        raise ValueError('An existing accepted EULA file is required')
    result = dict(kind=args.kind, mode=args.mode, passed=False, lifecycle='preparing',
                  plugin_sha256=sha(args.plugin_jar), server_sha256=sha(args.server_jar), processes=[],
                  scope='Disposable offline server. Real item factories; allocation of construction only. Shared host; no player, full-server performance, heap gate, or hardware acceptance claim.')
    args.result.parent.mkdir(parents=True, exist_ok=True)
    def save():
        args.result.write_text(json.dumps(result, indent=2) + '\n')
    def run(label, command):
        with (directory / (label + '.log')).open('x') as log:
            process = subprocess.Popen([str(x) for x in command], stdout=log, stderr=subprocess.STDOUT)
            info = dict(label=label, command=[str(x) for x in command], pid=process.pid)
            result['processes'].append(info); save()
            info['exit_code'] = process.wait(); save()
            if info['exit_code']:
                raise RuntimeError(label + ' failed; see log')
    server = None
    reader = None
    try:
        directory.mkdir(parents=True, exist_ok=True)
        for name in ['cache', 'libraries', 'versions']:
            shutil.copytree(args.runtime_directory / name, directory / name)
        (directory / 'plugins/StarGenesis').mkdir(parents=True)
        (directory / 'config').mkdir()
        shutil.copyfile(args.runtime_directory / 'config/paper-global.yml', directory / 'config/paper-global.yml')
        shutil.copyfile(args.plugin_jar, directory / 'plugins/StarGenesis.jar')
        shutil.copyfile(args.eula, directory / 'eula.txt')
        (directory / 'plugins/StarGenesis/config.yml').write_text('config-version: 1\nintegrations:\n  allow-real-settlement: false\n')
        with socket.socket() as sock:
            sock.bind(('127.0.0.1', 0)); port = sock.getsockname()[1]
        (directory / 'server.properties').write_text('\n'.join([
            'server-ip=127.0.0.1', f'server-port={port}', 'online-mode=false', 'enable-rcon=false',
            'view-distance=2', 'simulation-distance=2', 'spawn-protection=0', 'max-players=4',
            'level-type=minecraft:flat', 'generate-structures=false',
            'generator-settings={"layers":[{"block":"minecraft:bedrock","height":1}],"biome":"minecraft:plains"}', '']))
        if args.kind == 'folia':
            (directory / 'config/folia-global.yml').write_text('_version: 1\nthreaded-regions:\n  threads: 2\n')
        classes = directory / 'fixture-classes'; classes.mkdir()
        source = args.fixture_directory.resolve()
        result['sources'] = {p.name: sha(p) for p in source.iterdir() if p.is_file()}
        result['script_sha256'] = sha(Path(__file__))
        classpath = ':'.join(str(p.resolve()) for p in sorted((directory / 'libraries').rglob('*.jar')))
        run('compile-fixture', [args.java.parent / 'javac', '--release', '21', '-proc:none', '-cp', classpath,
                                '-d', classes, source / 'MenuItemFixture.java'])
        for name in ['plugin.yml', 'materials.txt']:
            shutil.copyfile(source / name, classes / name)
        fixture = directory / 'plugins/SgMenuItemFixture.jar'
        run('archive-fixture', [args.java.parent / 'jar', '--create', '--file', fixture, '-C', classes, '.'])
        result['fixture_sha256'] = sha(fixture)
        command = [str(args.java.resolve()), '-Xms128M', '-Xmx512M', '-XX:ActiveProcessorCount=4',
                   '-jar', str(args.server_jar.resolve()), '--nogui']
        server = subprocess.Popen(command, cwd=directory, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                  stderr=subprocess.STDOUT, text=True, bufsize=1)
        info = dict(label='server', pid=server.pid, command=command)
        result['processes'].append(info); result['lifecycle'] = 'running'; save()
        lines = []
        def consume():
            with (directory / 'server.log').open('x') as log:
                for line in server.stdout:
                    log.write(line); log.flush(); lines.append(line)
        reader = threading.Thread(target=consume); reader.start()
        def wait_for(marker, seconds):
            deadline = time.monotonic() + seconds
            while True:
                if any(marker in line for line in lines): return
                if server.poll() is not None or any('SGMENU FAILED' in line for line in lines):
                    raise RuntimeError('Server or fixture failed; see server.log')
                if time.monotonic() >= deadline: raise TimeoutError(marker)
                time.sleep(.1)
        wait_for('Done (', 180)
        if not any('real-settlement=disabled' in line for line in lines):
            raise RuntimeError('Expected disabled real settlement')
        server.stdin.write('menuitems ' + args.mode + '\n'); server.stdin.flush()
        wait_for('SGMENU DONE', 300)
        result['comparison'] = json.loads((directory / 'plugins/SgMenuItemFixture/comparison-summary.json').read_text())
        result['passed'] = result['comparison']['passed']
    except BaseException as failure:
        result['error'] = repr(failure)
    finally:
        if server is not None:
            if server.poll() is None:
                server.stdin.write('stop\n'); server.stdin.flush()
                try: server.wait(timeout=45)
                except subprocess.TimeoutExpired:
                    server.terminate()
                    try: server.wait(timeout=10)
                    except subprocess.TimeoutExpired: server.kill(); server.wait()
            if reader is not None: reader.join(timeout=5)
            info['exit_code'] = server.returncode
            result['passed'] = result['passed'] and server.returncode == 0
        result['lifecycle'] = 'finished'; save()
    print(json.dumps(result, indent=2))
    return 0 if result['passed'] else 1


if __name__ == '__main__':
    raise SystemExit(main())
