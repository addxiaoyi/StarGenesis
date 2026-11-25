#!/usr/bin/env python3
"""Owned local three-member etcd cluster, per-backend fault proxies, and exact-plugin store probes.

--serve exposes a JSON-lines control protocol for the Minecraft runtime harness. All listeners use
literal loopback addresses. No existing service or process is stopped by this script.
"""
import argparse
import base64
import hashlib
import http.client
import http.server
import json
import os
from pathlib import Path
import selectors
import signal
import ssl
import secrets
import socket
import subprocess
import threading
import time
import urllib.request
import uuid
import xml.etree.ElementTree as ET


def sha(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def port():
    with socket.socket() as listener:
        listener.bind(('127.0.0.1', 0))
        return listener.getsockname()[1]


def request(endpoint, method, body, timeout=3, context=None):
    data = json.dumps(body).encode()
    call = urllib.request.Request(endpoint + '/v3/' + method, data, {'Content-Type': 'application/json'})
    with urllib.request.urlopen(call, timeout=timeout, context=context) as response:
        return json.loads(response.read(2_000_000))


def encoded(value):
    return base64.b64encode(value.encode() if isinstance(value, str) else value).decode()


def make_tls(directory):
    directory.mkdir()
    os.environ.setdefault('SG_ARENA_TEST_TLS_PASSWORD', secrets.token_urlsafe(32))
    def run(arguments):
        subprocess.run(arguments, cwd=directory, check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    run(['openssl', 'req', '-x509', '-newkey', 'rsa:2048', '-nodes', '-keyout', 'ca.key', '-out', 'ca.crt',
         '-days', '1', '-subj', '/CN=StarGenesis local cluster test CA'])
    for name in ('server', 'proxy', 'hub_a', 'hub_b'):
        run(['openssl', 'req', '-newkey', 'rsa:2048', '-nodes', '-keyout', name + '.key', '-out', name + '.csr',
             '-subj', '/CN=' + name])
        (directory / (name + '.ext')).write_text('subjectAltName=IP:127.0.0.1\nextendedKeyUsage=serverAuth,clientAuth\n')
        run(['openssl', 'x509', '-req', '-in', name + '.csr', '-CA', 'ca.crt', '-CAkey', 'ca.key', '-CAcreateserial',
             '-out', name + '.crt', '-days', '1', '-extfile', name + '.ext'])
        if name.startswith('hub_'):
            run(['openssl', 'pkcs12', '-export', '-out', name + '.p12', '-inkey', name + '.key', '-in', name + '.crt',
                 '-certfile', 'ca.crt', '-passout', 'env:SG_ARENA_TEST_TLS_PASSWORD'])
    run(['keytool', '-importcert', '-alias', 'ca', '-file', 'ca.crt', '-keystore', 'trust.p12', '-storetype', 'PKCS12',
         '-storepass:env', 'SG_ARENA_TEST_TLS_PASSWORD', '-noprompt'])
    for path in directory.iterdir():
        path.chmod(0o600)
    context = ssl.create_default_context(cafile=str(directory / 'ca.crt'))
    context.minimum_version = ssl.TLSVersion.TLSv1_3
    context.load_cert_chain(directory / 'proxy.crt', directory / 'proxy.key')
    return context


class FaultProxy:
    def __init__(self, cluster, name):
        self.blocked = False
        self.drop_room_response = False
        self.dropped = 0
        self.index = 0
        proxy = self

        class Handler(http.server.BaseHTTPRequestHandler):
            def log_message(self, *_args):
                pass

            def do_POST(self):
                length = int(self.headers.get('Content-Length', '0'))
                if length < 1 or length > 800_000 or proxy.blocked:
                    self.send_error(503)
                    return
                body = self.rfile.read(length)
                drop = False
                if proxy.drop_room_response and self.path.endswith('/kv/txn'):
                    payload = json.loads(body)
                    for operation in payload.get('success', []):
                        put = operation.get('request_put', {})
                        if '/rooms/' in base64.b64decode(put.get('key', '')).decode():
                            proxy.drop_room_response = False
                            drop = True
                available = [entry for entry in cluster.members if entry['process'].poll() is None]
                if not available:
                    self.send_error(503)
                    return
                target = available[proxy.index % len(available)]
                proxy.index += 1
                connection = (http.client.HTTPSConnection('127.0.0.1', target['client_port'], timeout=2, context=cluster.tls_context)
                              if cluster.tls_context else http.client.HTTPConnection('127.0.0.1', target['client_port'], timeout=2))
                try:
                    connection.request('POST', self.path, body, {'Content-Type': 'application/json'})
                    response = connection.getresponse()
                    if self.path.endswith('/lease/keepalive'):
                        data = response.readline(800_001)
                    else:
                        data = response.read(800_001)
                    with (cluster.directory / 'bootstrap-wire.jsonl').open('a') as trace:
                        trace.write(json.dumps({'at': time.time(), 'proxy': name, 'member_port': target['client_port'], 'path': self.path, 'request': json.loads(body), 'response': json.loads(data)}) + '\n')
                    if drop:
                        proxy.dropped += 1
                        self.close_connection = True
                        self.connection.shutdown(socket.SHUT_RDWR)
                        return
                    self.send_response(response.status)
                    self.send_header('Content-Type', 'application/json')
                    self.send_header('Content-Length', str(len(data)))
                    self.end_headers()
                    self.wfile.write(data)
                except (OSError, http.client.HTTPException):
                    try:
                        self.send_error(503)
                    except OSError:
                        pass
                finally:
                    connection.close()

        self.http = http.server.ThreadingHTTPServer(('127.0.0.1', 0), Handler)
        if cluster.tls_context:
            context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            context.minimum_version = ssl.TLSVersion.TLSv1_3
            context.load_cert_chain(cluster.tls_directory / 'server.crt', cluster.tls_directory / 'server.key')
            context.load_verify_locations(cluster.tls_directory / 'ca.crt')
            context.verify_mode = ssl.CERT_REQUIRED
            self.http.socket = context.wrap_socket(self.http.socket, server_side=True)
        self.thread = threading.Thread(target=self.http.serve_forever, name='etcd-fault-' + name, daemon=True)
        self.thread.start()
        self.endpoint = ('https' if cluster.tls_context else 'http') + '://127.0.0.1:' + str(self.http.server_port)

    def close(self):
        self.http.shutdown()
        self.http.server_close()
        self.thread.join(timeout=3)


class Cluster:
    def __init__(self, binary, directory, tls=False):
        self.binary = str(Path(binary).resolve())
        self.directory = Path(directory)
        self.members = []
        self.proxies = {}
        self.history = []
        self.directory.mkdir(parents=True, exist_ok=False)
        self.tls_directory = self.directory / 'tls' if tls else None
        self.tls_context = make_tls(self.tls_directory) if tls else None
        self.scheme = 'https' if tls else 'http'
        clients = [port() for _ in range(3)]
        peers = [port() for _ in range(3)]
        initial = ','.join(f'm{i}={self.scheme}://127.0.0.1:{peers[i]}' for i in range(3))
        token = str(uuid.uuid4())
        try:
            for i in range(3):
                log = self.directory / f'm{i}.log'
                command = [self.binary, '--name', f'm{i}', '--data-dir', str(self.directory / f'm{i}'),
                           '--listen-client-urls', f'{self.scheme}://127.0.0.1:{clients[i]}',
                           '--advertise-client-urls', f'{self.scheme}://127.0.0.1:{clients[i]}',
                           '--listen-peer-urls', f'{self.scheme}://127.0.0.1:{peers[i]}',
                           '--initial-advertise-peer-urls', f'{self.scheme}://127.0.0.1:{peers[i]}',
                           '--initial-cluster', initial, '--initial-cluster-token', token, '--log-level', 'warn']
                if tls:
                    for prefix in ('', 'peer-'):
                        command += ['--' + prefix + 'cert-file', str(self.tls_directory / 'server.crt'),
                                    '--' + prefix + 'key-file', str(self.tls_directory / 'server.key'),
                                    '--' + prefix + 'trusted-ca-file', str(self.tls_directory / 'ca.crt'),
                                    '--' + prefix + 'client-cert-auth']
                with log.open('wb') as output:
                    child = subprocess.Popen(command, stdout=output, stderr=subprocess.STDOUT)
                self.members.append({'process': child, 'client_port': clients[i], 'log': str(log), 'command': command})
            deadline = time.monotonic() + 30
            while True:
                if any(member['process'].poll() is not None for member in self.members):
                    raise RuntimeError('Owned etcd member exited before becoming ready')
                try:
                    self.cluster_id = self.call('kv/range', {'key': encoded('probe')})['header']['cluster_id']
                    break
                except Exception:
                    if time.monotonic() > deadline:
                        raise
                    time.sleep(.2)
            self.proxies = {name: FaultProxy(self, name) for name in ('hub_a', 'hub_b')}
        except BaseException:
            self.close()
            raise

    def call(self, method, body):
        for entry in self.members:
            if entry['process'].poll() is not None:
                continue
            try:
                return request(self.scheme + '://127.0.0.1:' + str(entry['client_port']), method, body, context=self.tls_context)
            except Exception:
                continue
        raise RuntimeError('No reachable etcd quorum')

    def get(self, key):
        values = self.call('kv/range', {'key': encoded(key)}).get('kvs', [])
        return base64.b64decode(values[0]['value']) if values else None

    def control(self, operation):
        action = operation['action']
        self.history.append({'at': time.time(), **operation})
        if action in ('partition', 'heal'):
            self.proxies[operation['server']].blocked = action == 'partition'
        elif action == 'drop-room-response':
            self.proxies[operation['server']].drop_room_response = True
        elif action in ('lose-quorum', 'restore-quorum'):
            for entry in self.members[:2]:
                if entry['process'].poll() is None:
                    entry['process'].send_signal(signal.SIGSTOP if action == 'lose-quorum' else signal.SIGCONT)
        elif action == 'stop-member':
            child = self.members[operation.get('index', 0)]['process']
            child.terminate()
            child.wait(timeout=10)
        elif action == 'get':
            value = self.get(operation['key'])
            return {'value': None if value is None else encoded(value)}
        elif action == 'put':
            self.call('kv/put', {'key': encoded(operation['key']), 'value': operation['value']})
        else:
            raise ValueError('Unknown cluster fault action')
        return {'ok': True}

    def metadata(self):
        return {'cluster_id': self.cluster_id, 'tls_directory': str(self.tls_directory) if self.tls_directory else None, 'endpoints': {key: proxy.endpoint for key, proxy in self.proxies.items()},
                'members': [{'pid': member['process'].pid, 'command': member['command']} for member in self.members],
                'etcd_sha256': sha(self.binary)}

    def close(self):
        for proxy in self.proxies.values():
            proxy.close()
        for member in self.members:
            child = member['process']
            if child.poll() is None:
                child.send_signal(signal.SIGCONT)
                child.terminate()
            try:
                child.wait(timeout=10)
            except subprocess.TimeoutExpired:
                child.kill()
                child.wait(timeout=5)
        return [{'pid': member['process'].pid, 'exit_code': member['process'].returncode,
                 'log': member['log'], 'sha256': sha(member['log'])} for member in self.members]


class Probe:
    def __init__(self, java, classpath, server, cluster, directory):
        self.name = server
        self.commands = []
        self.log = (Path(directory) / f'{server}.probe.log').open('w')
        self.stderr = (Path(directory) / f'{server}.probe.stderr').open('w')
        self.child = subprocess.Popen([java, '-Xmx128m', '-XX:ActiveProcessorCount=2', '-cp', classpath,
                'dev.stargenesis.paper.ArenaClusterProbe', server, 'fault_test', cluster.cluster_id,
                cluster.proxies[server].endpoint, str(Path(directory) / (server + '-published'))]
                + ([str(cluster.tls_directory)] if cluster.tls_directory else []),
                stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=self.stderr, text=True, bufsize=1)
        self.selector = selectors.DefaultSelector()
        self.selector.register(self.child.stdout, selectors.EVENT_READ)
        try:
            if self.read() != 'READY':
                raise RuntimeError('Probe did not initialize')
        except BaseException:
            if self.child.poll() is None:
                self.child.kill()
            self.child.wait(timeout=5)
            self.selector.close()
            self.child.stdin.close()
            self.child.stdout.close()
            self.log.close()
            self.stderr.close()
            raise

    def read(self):
        if not self.selector.select(12):
            raise TimeoutError('Probe response deadline exceeded')
        line = self.child.stdout.readline().strip()
        if not line:
            raise RuntimeError('Probe exited unexpectedly')
        self.log.write(line + '\n')
        self.log.flush()
        return line

    def command(self, command, error=False):
        self.commands.append(command)
        self.log.write('> ' + command + '\n')
        self.child.stdin.write(command + '\n')
        self.child.stdin.flush()
        result = self.read()
        if not result.startswith('ERROR ' if error else 'OK'):
            raise AssertionError(command + ': ' + result)
        return result.removeprefix('OK ').strip()

    def close(self):
        if self.child.poll() is None:
            self.command('CLOSE')
            self.child.wait(timeout=10)
        self.selector.close()
        self.child.stdin.close()
        self.child.stdout.close()
        self.log.close()
        self.stderr.close()
        return {'pid': self.child.pid, 'exit_code': self.child.returncode}


def wait_owner(probe, expected, timeout=35):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        response = probe.command('POLL')
        if response.startswith(expected + '|true|'):
            return response
        time.sleep(.2)
    raise AssertionError('No automatic takeover: ' + response)


def store_faults(args):
    directory = Path(args.directory).resolve()
    if directory.exists() or Path(args.result).exists():
        raise ValueError('Use fresh result and working paths')
    directory.mkdir(parents=True)
    result = {'passed': False, 'scope': 'Three real etcd members and two production store probes on a shared local host; '
              'not Minecraft, human, physical power-loss or isolated performance acceptance.', 'checks': {},
              'plugin_sha256': sha(args.plugin_jar), 'script_sha256': sha(__file__), 'started_at': time.time()}
    cluster, probes = None, []

    def check(name, value=True):
        result['checks'][name] = bool(value)
        if not value:
            raise AssertionError(name)

    try:
        report = next(Path('stargenesis-paper/target/surefire-reports').glob('TEST-*.xml'))
        properties = {prop.attrib['name']: prop.attrib['value'] for prop in ET.parse(report).findall('.//property')}
        dependencies = [path for path in properties['java.class.path'].split(os.pathsep) if path.endswith('.jar')]
        classes = directory / 'probe-classes'
        classes.mkdir()
        classpath = os.pathsep.join([str(Path(args.plugin_jar).resolve()), str(classes), *dependencies])
        fixture = Path('scripts/fixtures/ArenaClusterProbe.java')
        result['fixture_sha256'] = sha(fixture)
        subprocess.run([str(Path(args.java).with_name('javac')), '-proc:none', '-cp', classpath, '-d', str(classes), str(fixture)], check=True)
        cluster = Cluster(args.etcd, directory / 'etcd', args.tls)
        result['cluster'] = cluster.metadata()
        if args.tls:
            no_certificate = ssl.create_default_context(cafile=str(cluster.tls_directory / 'ca.crt'))
            try:
                request(cluster.proxies['hub_a'].endpoint, 'kv/range', {'key': encoded('probe')}, context=no_certificate)
                raise AssertionError('Anonymous TLS client was accepted')
            except (OSError, http.client.HTTPException):
                check('mutual_tls_rejects_client_without_certificate')
        a = Probe(args.java, classpath, 'hub_a', cluster, directory); probes.append(a)
        b = Probe(args.java, classpath, 'hub_b', cluster, directory); probes.append(b)
        check('one_owner_only', a.command('POLL') == 'hub_a|true|0' and b.command('POLL') == 'hub_a|false|0')
        a.command('SEED')
        room = str(uuid.uuid4())
        players = [str(uuid.UUID(int=index)) for index in range(1, 5)]
        key = '/stargenesis/arena/fault_test/rooms/' + room
        a.command(f'CREATE {room} {players[0]}')
        for player, slot in zip(players, ['red:1', 'red:2', 'blue:1', 'blue:2']):
            a.command(f'JOIN {room} {player} {slot}')
        a.command(f'START {room} {players[0]}')
        a.command(f'ACT {room} {players[0]} 0 EAST')
        saved = a.command('SNAPSHOT ' + room)
        committed = cluster.get(key)
        check('replicated_room_includes_complete_dependency_closure', b'cluster:leaf' in committed and b'cluster:middle' in committed
              and not (directory / 'hub_b-published').exists())

        cluster.control({'action': 'partition', 'server': 'hub_a'})
        a.command(f'ACT {room} {players[1]} 0 WAIT', error=True)
        check('partitioned_owner_cannot_commit', cluster.get(key) == committed)
        wait_owner(b, 'hub_b')
        check('automatic_takeover_preserves_exact_roster_pending_action_and_world', b.command('SNAPSHOT ' + room) == saved)
        cluster.control({'action': 'heal', 'server': 'hub_a'})
        check('old_owner_discovers_successor', a.command('POLL').startswith('hub_b|false|'))
        a.command(f'ACT {room} {players[1]} 0 WAIT', error=True)
        check('old_owner_is_fenced_after_network_recovery', cluster.get(key) == committed)
        for player in players[1:]:
            b.command(f'ACT {room} {player} 0 WAIT')
        completed = cluster.get(key)
        check('successor_can_finish_preserved_round', completed != committed)

        cluster.control({'action': 'drop-room-response', 'server': 'hub_b'})
        b.command(f'ACT {room} {players[0]} 1 WAIT', error=True)
        ambiguous = cluster.get(key)
        check('lost_commit_response_changes_authoritative_state_and_revokes_local_authority', ambiguous != completed
              and cluster.proxies['hub_b'].dropped == 1)
        b.command('GUARD', error=True)
        wait_owner(a, 'hub_a')
        check('uncertain_commit_is_reloaded_before_any_retry', a.command('SNAPSHOT ' + room) != b.command('SNAPSHOT ' + room))
        a.command(f'ACT {room} {players[0]} 1 WAIT')
        check('same_action_retry_preserves_checkpoint_bytes', cluster.get(key) == ambiguous)

        cluster.control({'action': 'lose-quorum'})
        a.command(f'ACT {room} {players[1]} 1 WAIT', error=True)
        b.command('POLL', error=True)
        check('no_quorum_stops_both_writers')
        cluster.control({'action': 'restore-quorum'})
        deadline = time.monotonic() + 10
        while True:
            try:
                check('quorum_recovery_does_not_invent_uncommitted_action', cluster.get(key) == ambiguous)
                break
            except RuntimeError:
                if time.monotonic() > deadline: raise
                time.sleep(.2)
        wait_owner(a, 'hub_a')
        cluster.control({'action': 'stop-member', 'index': 2})
        a.command(f'ACT {room} {players[1]} 1 WAIT')
        check('one_etcd_member_failure_retains_quorum_progress', cluster.get(key) != ambiguous)
        a.command('DELETE ' + room)
        check('deletion_is_replicated', cluster.get(key) is None)
        a.close()
        wait_owner(b, 'hub_b')
        check('deleted_room_cannot_resurrect_on_takeover', b.command('POLL') == 'hub_b|true|0')
        result['passed'] = True
    except BaseException as failure:
        import traceback
        result['error'] = ''.join(traceback.format_exception(failure))
    finally:
        result['probes'] = []
        for probe in probes:
            try: result['probes'].append(probe.close())
            except Exception as failure:
                if probe.child.poll() is None: probe.child.kill(); probe.child.wait(timeout=5)
                result['probes'].append({'cleanup_error': str(failure), 'exit_code': probe.child.returncode})
                result['passed'] = False
        if cluster:
            result['faults'] = cluster.history
            result['members'] = cluster.close()
        result['finished_at'] = time.time()
        Path(args.result).parent.mkdir(parents=True, exist_ok=True)
        Path(args.result).write_text(json.dumps(result, indent=2) + '\n')
        print(json.dumps(result))
    return 0 if result['passed'] else 1


def main():
    def terminate_owned_cluster(_signal, _frame):
        raise SystemExit('Owned cluster harness was terminated')
    signal.signal(signal.SIGTERM, terminate_owned_cluster)
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--etcd', required=True)
    parser.add_argument('--directory', required=True)
    parser.add_argument('--serve', action='store_true')
    parser.add_argument('--tls', action='store_true')
    parser.add_argument('--plugin-jar')
    parser.add_argument('--java')
    parser.add_argument('--result')
    args = parser.parse_args()
    if not args.serve:
        if not all((args.plugin_jar, args.java, args.result)): parser.error('Store probes need --plugin-jar, --java and --result')
        return store_faults(args)
    cluster = Cluster(args.etcd, Path(args.directory).resolve(), args.tls)
    try:
        print(json.dumps(cluster.metadata()), flush=True)
        import sys
        for line in sys.stdin:
            command = json.loads(line)
            if command['action'] == 'close': break
            try: print(json.dumps(cluster.control(command)), flush=True)
            except Exception as failure: print(json.dumps({'error': str(failure)}), flush=True)
    finally:
        print(json.dumps({'closed': cluster.close(), 'faults': cluster.history}), flush=True)
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
