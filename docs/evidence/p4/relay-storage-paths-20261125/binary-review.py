"""Independent path-fault packet and checkpoint verification; no production classes used."""
from pathlib import Path
import base64, datetime, hashlib, hmac, importlib.util, json, sys
sys.dont_write_bytecode = True

def module(name):
    spec = importlib.util.spec_from_file_location(name, Path(__file__).with_name(name + '-decoder.py'))
    result = importlib.util.module_from_spec(spec); spec.loader.exec_module(result); return result

protocol, factory, arena = (module(name) for name in ['protocol', 'factory', 'arena'])
sha = lambda value: hashlib.sha256(value).hexdigest()
SENDER = factory.offline('SgRelaySource')
RECIPIENT = factory.offline('SgRelayTarget')
FAULTS = ['data-link','data-dangling','relay-link','relay-dangling','outbox-link','outbox-dangling',
          'packet-link','packet-dangling','packet-directory']

def arena_packet(encoded, secret=None):
    assert 64 <= len(encoded) <= 8192
    if secret is not None: assert hmac.compare_digest(hmac.digest(secret, encoded[:-32], 'sha256'), encoded[-32:])
    reader = factory.Reader(encoded[:-32])
    assert [reader.number('>I'), reader.number('>I'), reader.number('>B')] == [0x53474143, 1, 0]
    assert [reader.text('>H',32), reader.text('>H',32)] == ['hub_a','hub_b']
    identity, actor = reader.identity(), reader.identity()
    created, expires = reader.number('>q'), reader.number('>q')
    assert actor == SENDER and created > 0 and expires-created == 30_000
    assert reader.number('>B') == 1 and reader.text('>H') == 'rooms'
    reader.end()
    return {'id': identity, 'created_at_millis': created, 'expires_at_millis': expires, 'arguments': ['rooms']}

def review(directory, raw, secret=None):
    directory = Path(directory)
    evidence = raw['relay_outbox_paths']; domain = evidence['domain']
    assert [record['name'] for record in evidence['faults']] == FAULTS
    assert domain in ['protocol','factory','arena']
    reports = []
    for index, record in enumerate(evidence['faults']):
        name = record['name']
        assert record['no_terminal_reply'] and record['response_read_rejected'] and record['dispatch_read_rejected']
        for suffix in ['rejects_response_and_dispatch','retains_original_packet','repair_and_replay_preserve_target']:
            assert raw['checks'][f'{domain}_outbox_path_{name}_{suffix}'] is True
        encoded = base64.b64decode(record['packet'], validate=True)
        assert sha(encoded) == record['packet_sha256']
        if domain == 'protocol':
            packet = protocol.packet({'encoded':record['packet'], 'sha256':record['packet_sha256'],
                'message_id':record['message_id'], 'sequence':70+index}, secret, SENDER, RECIPIENT)
        elif domain == 'factory':
            packet = factory.packet(encoded, secret)
            assert packet['id'] == record['message_id'] and packet['arguments'] == ['status']
        else:
            packet = arena_packet(encoded, secret)
            assert packet['id'] == record['message_id']
            end_millis = datetime.datetime.fromisoformat(record['finished_at'].replace('Z','+00:00')).timestamp()*1000
            assert end_millis < packet['expires_at_millis'], 'Arena repaired and replayed within original signed lifetime'
        snapshots = {}
        assert set(record['snapshots']) == {'before','blocked','repaired','before_replay','replayed'}
        for label, snapshot in record['snapshots'].items():
            path = directory/snapshot['file']; value=path.read_bytes()
            assert sha(value) == snapshot['sha256']
            if domain == 'protocol': snapshots[label] = protocol.inbox(path, RECIPIENT)
            elif domain == 'factory': snapshots[label] = factory.factory(value)
            else:
                decoded = arena.checkpoint(value)
                assert decoded['id'] == raw['arena_room_id'] and decoded['host'] == RECIPIENT
                assert decoded['reference'] == ['genesis:arena_ruleset','1.1.0',arena.RULE_HASH]
                assert decoded['tick'] == 0 and decoded['revision'] == 0 and not decoded['started']
                assert decoded['seats'] == decoded['pending'] == {}
                assert decoded['positions'] == arena.POSITIONS and decoded['points'] == {'blue':0,'red':0}
                assert decoded['stateHash'] == arena.state_hash(0, decoded['positions'])
                snapshots[label] = decoded
        assert snapshots['blocked'] == snapshots['repaired']
        assert snapshots['before_replay'] == snapshots['replayed']
        if domain == 'protocol':
            assert snapshots['before']['entries'] == snapshots['before_replay']['entries'] == []
            message, = snapshots['blocked']['entries']
            assert message['session_id'] == record['message_id'] and message['sender'] == SENDER
            assert message['recipient'] == RECIPIENT and message['payload'] == f'8:sequence=2:{70+index}'
            assert message['sent_at'] == packet['created_at_millis'] and message['expires_at'] == packet['expires_at_millis']
            assert snapshots['blocked']['receipts'][record['message_id']] == packet['expires_at_millis']
            assert snapshots['blocked']['receipts'] == snapshots['before_replay']['receipts']
            assert record['message_id'] not in snapshots['before']['receipts']
            assert '跨服协议消息已写入目标收件箱' in record['repaired_response']
            assert '跨服协议消息已写入目标收件箱' in record['replayed_response']
        else:
            assert all(value == snapshots['before'] for value in snapshots.values())
            if domain == 'factory':
                assert snapshots['before']['tick'] == 0 and snapshots['before']['actions'] == 0
                assert '虚拟工厂 factory-main' in record['repaired_response'] and record['repaired_response']==record['replayed_response']
            else:
                assert raw['arena_room_id'] in record['repaired_response'] and raw['arena_room_id'] in record['replayed_response']
                assert record['repaired_response'].startswith('远程竞技结果 | ') and record['replayed_response'].startswith('远程竞技结果 | ')
        reports.append({'name':name, 'packet':packet, 'snapshots':snapshots})
    report={'domain':domain, 'faults':reports, 'snapshot_count':45, 'packets':9,
            'hmac_verified_locally':secret is not None}
    if domain == 'protocol':
        report['existing_storage_regression'] = protocol.review_storage(directory, raw, secret)
    if domain == 'factory':
        final = factory.factory((directory/'hub_b/plugins/StarGenesis/factory-v1.checkpoint').read_bytes())
        receipts = factory.receipts((directory/'hub_b/plugins/StarGenesis/factory-relay/inbox-v1.checkpoint').read_bytes())
        assert final['tick']==5 and final['balances']['player:'+SENDER.replace('-','')]['factory:component']==28
        assert all(row['state']==1 for row in receipts.values())
        for item in reports:
            packet=item['packet'];receipt=receipts[packet['id']]
            assert receipt['digest']==packet['digest'] and '虚拟工厂 factory-main' in receipt['response']
        report.update(final=final,final_receipts=len(receipts))
    return report

if __name__=='__main__':
    root=Path(sys.argv[1]);raw=json.loads((root/'result.json').read_text())
    print(json.dumps(review(root,raw),indent=2))
