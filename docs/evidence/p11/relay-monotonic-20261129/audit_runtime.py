"""Independently decode captured packets and persisted state; optional local HMAC validation."""
import base64, hashlib, json, re, sys, tarfile
from pathlib import Path
import arena_review, factory_review, protocol_review

base = Path(sys.argv[1]).resolve()
live = '--live' in sys.argv[2:]
archive = tarfile.open(base/'runtime-logs.tar.gz') if (base/'runtime-logs.tar.gz').exists() else None
def read(name):
    return archive.extractfile(name).read() if archive is not None else (base/name).read_bytes()
sha = lambda data: hashlib.sha256(data).hexdigest()
results = {}
authenticated = 0
with tarfile.open(base/'source.tar.gz') as source:
    rules = json.loads(source.extractfile('stargenesis-design/src/main/resources/examples/arena_ruleset-v2.json').read())

for domain in ['protocol','factory','arena']:
    for kind in ['paper','folia']:
        label = kind+'-'+domain
        r = json.loads((base/(label+'-runtime.json')).read_text())
        assert r['passed'] and all(r['checks'].values())
        evidence = r[domain+'_outbox_worker']
        prefix = label+'-runtime/'
        secret = None
        if live:
            config = (base/prefix/'hub_a/plugins/StarGenesis/config.yml').read_text()
            secret = base64.b64decode(re.search(r"(?m)^    hub_b:\s*['\"]?([^\s'\"]+)",config)[1],validate=True)
        snapshots = {}
        decode = protocol_review.checkpoint if domain == 'protocol' else arena_review.decode
        for name, row in evidence.get('snapshots',{}).items():
            raw = read(prefix+row['file']); assert sha(raw) == row['sha256']
            snapshots[name] = decode(raw)
        decoder = {'protocol':protocol_review.packet,'factory':factory_review.packet,'arena':arena_review.packet}[domain]
        packets = {}
        for row in evidence.get('packets',[]) + ([evidence] if domain == 'factory' else []):
            raw = base64.b64decode(row['packet_base64'],validate=True)
            assert sha(raw) == row['packet_sha256']
            packets[row.get('label','collection')] = decoder(raw,secret)
            if live: authenticated += 1
        if domain == 'protocol':
            assert snapshots['after-ack'] == snapshots['after-replay'] == snapshots['after-cleanup']
            final = snapshots['after-restart']
            assert len(final['entries']) == 4
            for name in ['save','ack','expiry','shutdown']:
                p = packets[name]
                assert final['owner'] == p['owner']
                assert final['receipts'][p['id']] == dict(expires=p['expires'],request_digest=p['request_digest'])
                assert sum(row['payload'] == p['payload'] for row in final['entries']) == 1
            assert packets['expired']['id'] not in final['receipts']
            assert {e['payload'] for e in final['entries']} == {'8:sequence=2:'+str(i) for i in [90,91,92,94]}
        elif domain == 'arena':
            assert all(s == snapshots['initial'] for s in snapshots.values())
            for state in snapshots.values(): arena_review.state_hash(state,rules)
            assert all(p['expires']-p['created'] == 30_000 for p in packets.values())
        else:
            root = prefix+'hub_b/plugins/StarGenesis/'
            encoded = read(root+'factory-v1.checkpoint')
            final = factory_review.factory(encoded)
            assert sha(encoded) == evidence['before']['checkpoint'] == evidence['after']['checkpoint']
            receipts = factory_review.receipts(read(root+'factory-relay/inbox-v1.checkpoint'))
            packet = packets['collection']
            assert packet['id'] == evidence['request_id']
            assert receipts[packet['id']]['digest'] == packet['digest']
            assert receipts[packet['id']]['state'] == 1 and '已领取 2 个组件' in receipts[packet['id']]['response']
            shutdown = r['factory_outbox_shutdown_packet']
            raw = base64.b64decode(shutdown['packet_base64'],validate=True)
            assert sha(raw) == shutdown['sha256']
            packet = factory_review.packet(raw,secret)
            assert receipts[packet['id']]['digest'] == packet['digest'] and receipts[packet['id']]['state'] == 1
            if live: authenticated += 1
        results[label] = dict(packets=len(packets)+(domain=='factory'),snapshots=len(snapshots),checks=len(r['checks']))

if archive: archive.close()
if live:
    (base/'hmac-audit.json').write_text(json.dumps(dict(verified=True,packets=authenticated,temporary_keys_archived=False),indent=2)+'\n')
print(json.dumps(dict(passed=True,runtime=results),indent=2))
