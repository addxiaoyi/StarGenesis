"""Independent SGPS byte, field and wrapper-contract checks; no JVM is loaded."""
import hashlib
import json
import struct
import sys
import uuid
from pathlib import Path

SHA = lambda data: hashlib.sha256(data).hexdigest()

def decode(raw):
    assert 60 <= len(raw) <= 4 * 1048576
    assert hashlib.sha256(raw[:-32]).digest() == raw[-32:]
    payload = raw[:-32]; offset = 0
    def take(count):
        nonlocal offset
        assert 0 <= count <= len(payload) - offset
        value = payload[offset:offset+count]; offset += count; return value
    def number(fmt): return struct.unpack(fmt, take(struct.calcsize(fmt)))[0]
    def text(): return take(number('>H')).decode('ascii')
    assert [number('>I'),number('>I')] == [0x53475053,1]
    assert str(uuid.UUID(bytes=take(16))) == '00000000-0000-0000-0000-000000000001'
    domain = text(); count = number('>i'); assert 0 <= count <= 8
    fields = {}
    for _ in range(count):
        key = text(); size = number('>i'); assert 1 <= size <= 1048576 and key not in fields
        fields[key] = take(size)
    assert list(fields) == sorted(fields) and offset == len(payload)
    return domain, fields

def audit(root):
    root = Path(root); values = {}; outputs = {}
    for label in ['baseline','java21','java25']:
        folder = root/(label+'-verify'); results = json.loads((folder/'results.json').read_text())
        assert len(results) == 286
        values[label] = results; outputs[label] = {}
        for name, result in results.items():
            if result.get('accepted') is False:
                assert name.split('-')[0] in ['unknown','other','corrupt'] and len(result['causes']) >= 1
                continue
            raw = (folder/(name+'.state')).read_bytes(); assert SHA(raw) == result['file_sha256']
            domain, fields = decode(raw); assert len(fields) == result['field_count']
            count = int(name.split('-')[1]); assert count in [1,2,8]
            if name.startswith('fields-'):
                assert domain == 'program'; mask = int(name.split('-')[2]); assert 0 <= mask < 1 << count
                expected = {'field-'+str(index):bytes((index*7+offset*31)%256 for offset in range(256))
                            for index in range(count) if mask & (1 << index)}
                assert result['writes'] == result['legacy_reads'] == 0 and result['barriers'] == 16
            else:
                assert domain == 'legacy'; expected = {'field-'+str(index):bytes([99]) for index in range(count)}
            assert fields == expected; outputs[label][name] = raw
        assert len(outputs[label]) == 265
    assert values['baseline'] == values['java21'] == values['java25']
    assert outputs['baseline'] == outputs['java21'] == outputs['java25']
    return dict(cases_per_artifact=286, valid_records_per_artifact=265, independently_decoded_records=795,
                rejected_cases_per_artifact=21, exact_bytes_and_exceptions_equal=True,
                authoritative_reads_without_pdc_access=True, directory_barriers_preserved=True)

if __name__ == '__main__': print(json.dumps(audit(sys.argv[1]), indent=2))
