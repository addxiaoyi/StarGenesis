"""Independently inspect frozen chip/inbox envelopes; no production codec dependency."""
from pathlib import Path
import hashlib, json, re, struct, uuid, sys

base = Path(sys.argv[1]).resolve() if len(sys.argv) > 1 else Path(__file__).resolve().parent
starter = 'genesis:protocol'

def sha(data):
    return hashlib.sha256(data).hexdigest()

class Reader:
    def __init__(self, data): self.data, self.at = data, 0
    def take(self, n):
        assert 0 <= n <= len(self.data) - self.at
        result = self.data[self.at:self.at+n]; self.at += n
        return result
    def integer(self): return struct.unpack('>i', self.take(4))[0]
    def long(self): return struct.unpack('>q', self.take(8))[0]
    def owner(self): return str(uuid.UUID(bytes=self.take(16)))
    def string(self, short=False):
        size = struct.unpack('>H', self.take(2))[0] if short else self.integer()
        return self.take(size).decode('utf-8')
    def end(self): assert self.at == len(self.data)

def envelope(data, expected_owner, expected_domain):
    assert sha(data[:-32]) == data[-32:].hex()
    r = Reader(data[:-32]); assert r.integer() == 0x53475053 and r.integer() == 1
    assert r.owner() == expected_owner and r.string(True) == expected_domain
    count = r.integer(); assert count == 1
    key, value = r.string(True), r.take(r.integer()); r.end()
    assert key == expected_domain+'-v1'
    return value

def decode(inner, owner, domain, corrupt=False):
    r = Reader(inner); magic, version = r.integer(), r.integer()
    assert r.owner() == owner
    if domain == 'protocol-chips':
        assert magic == (0 if corrupt else 0x53475043) and version == 1
        count = r.integer(); assert 0 <= count <= 64
        unlocked = [r.string() for _ in range(count)]; equipped = r.string(); r.end()
        assert unlocked == sorted(set(unlocked))
        assert all(re.fullmatch(r'[a-z][a-z0-9_-]{0,31}:[a-z0-9][a-z0-9_./-]{0,94}', x) for x in unlocked)
        assert not equipped or equipped in unlocked
        return dict(unlocked=unlocked, equipped=equipped, corrupt=corrupt)
    assert domain == 'protocol-inbox' and magic == 0x53475049 and version == 2
    count = r.integer(); assert 0 <= count <= 128
    messages = []
    for _ in range(count):
        seq, sent, expiry, sender, recipient = r.long(), r.long(), r.long(), r.owner(), r.owner()
        protocol, payload, name, session = r.string(), r.string(), r.string(), r.owner()
        assert seq >= 0 and 0 <= sent < expiry and recipient == owner and protocol == starter
        assert re.fullmatch(r'8:sequence=3:[0-9]{3}', payload)
        messages.append(dict(sequence=seq, sent=sent, expiry=expiry, sender=sender,
                             recipient=recipient, payload=payload, name=name, session=session))
    assert r.integer() == 0; r.end()
    assert len({(m['session'], m['sender'], m['sequence'], m['sent']) for m in messages}) == count
    return messages

def review(prefix):
    directory = base/prefix
    result = json.loads((directory/'result.json').read_text())
    assert result['lifecycle'] == 'completed' and not result.get('cleanup_error')
    decoded = {}
    for name, metadata in result['checkpoints'].items():
        data = (directory/'checkpoints'/f'{name}.state').read_bytes()
        assert sha(data) == metadata['sha256']
        inner = envelope(data, metadata['owner'], metadata['domain'])
        decoded[name] = decode(inner, metadata['owner'], metadata['domain'], name.startswith('corrupt-inner-') and name != 'corrupt-inner-retry')
    def state(name, unlocked, equipped=''):
        assert decoded[name] == dict(unlocked=unlocked, equipped=equipped, corrupt=False), (name, decoded[name])
    state('before-reset-unlocked', [starter]); state('reset-empty', [])
    if prefix == 'before':
        assert not result['passed']
        assert result['checks'] == {'reset_open_menu_next_click_unlocks_without_resurrecting_equipment': False}
        state('after-reset-click', [starter], starter)
        assert '装备芯片' in result['views']['reset-empty'][15]
        report = dict(passed=True, checkpoints=len(decoded), old_jar_regression='Confirmed: reset writes empty chip state; held menu click resurrects both unlock and equipment.')
    else:
        assert result['passed'] and all(result['checks'].values())
        state('after-reset-click', [starter])
        empty_names = ['reset-equipped-empty', 'unlock_write_failure_preserves_empty_state_and_menu', 'reset-write-retry', 'reset-read-retry', 'before-crash-reset', 'after-crash-reset']
        for name in empty_names: state(name, [])
        for name in ['unlock-write-retry', 'equip_read_failure_preserves_unlocked_state_and_menu', 'corrupt-inner-retry', 'reset-write-denied']: state(name, [starter])
        for name in ['equip-read-retry', 'reset-read-denied', 'final-owner-chips', 'final-peer-chips']: state(name, [starter], starter)
        for name in ['external-before-click', 'external-refreshed']: state(name, [starter, 'test:external'])
        state('external-equipped', [starter, 'test:external'], starter)
        for name in ['same-action-refreshed', 'before-normal-restart', 'after-normal-restart']: state(name, [starter, 'test:external', 'test:second'], starter)
        for a, b in [('external-before-click', 'external-refreshed'), ('corrupt-inner-before', 'corrupt-inner-after'), ('before-normal-restart', 'after-normal-restart'), ('before-crash-reset', 'after-crash-reset')]:
            assert result['checkpoints'][a]['sha256'] == result['checkpoints'][b]['sha256']
        owner, peer = result['owners']
        for name, sequences, sender, recipient, display in [
            ('peer-received-101', [101], owner, peer, 'SgChipOwner'),
            ('final-peer-inbox', [101, 201, 203], owner, peer, 'SgChipOwner'),
            ('final-owner-inbox', [103], peer, owner, 'SgChipPeer')]:
            messages = decoded[name]
            assert [m['payload'] for m in messages] == [f'8:sequence=3:{n}' for n in sequences]
            assert all(m['sender'] == sender and m['recipient'] == recipient and m['name'] == display for m in messages)
        assert len({m['session'] for m in decoded['final-peer-inbox']}) == 3
        assert result['views']['inbox-before-reset'] == result['views']['inbox-after-reset']
        assert '解锁公开芯片' in result['views']['reset-empty'][15]
        assert '装备芯片' in result['views']['after-reset-click'][15]
        assert '解锁公开芯片' in result['views']['external-before-click'][15]
        assert '装备芯片' in result['views']['external-refreshed'][15]
        life = result['lifecycles']; assert len(life) == 3
        assert life[0]['exit_code'] == life[2]['exit_code'] == 0 and life[1]['signal'] == 'SIGKILL'
        report = dict(passed=True, checkpoints=len(decoded), checks=len(result['checks']), valid_chip_checkpoints=sum(m['domain']=='protocol-chips' and not name.startswith('corrupt-inner-b') and not name.startswith('corrupt-inner-a') for name,m in result['checkpoints'].items()),
                      intentionally_invalid_inner_checkpoints=2, inbox_checkpoints=3,
                      delivered_sequences=dict(owner=[103], peer=[101,201,203]), denied_sequences=[102,104,202])
    (directory/'independent-review.json').write_text(json.dumps(report, ensure_ascii=False, indent=2)+'\n')
    return result, report

results = {kind: review(kind) for kind in ['paper', 'folia']}
paper, folia = results['paper'][0], results['folia'][0]
assert paper['checkpoints'].keys() == folia['checkpoints'].keys()
corresponding = 0
for name, metadata in paper['checkpoints'].items():
    if metadata['domain'] == 'protocol-chips':
        assert metadata['sha256'] == folia['checkpoints'][name]['sha256']; corresponding += 1
print(json.dumps(dict(reviews={k:v[1] for k,v in results.items()}, corresponding_chip_bytes_match=corresponding), ensure_ascii=False, indent=2))
