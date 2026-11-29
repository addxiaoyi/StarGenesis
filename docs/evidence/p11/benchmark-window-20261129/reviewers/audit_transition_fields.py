"""Supplement the frozen record reviewer with exact document-field transition checks."""
import copy
import hashlib
import json
from pathlib import Path

from audit_personal_records import decode


def audit(directory):
    directory = Path(directory)
    rows = [json.loads(line) for line in (directory / 'personal-transactions.jsonl').read_text().splitlines()]
    count = 0
    for row in rows:
        if row['stage'] != 'transaction' or row['domain'] not in ['program', 'blueprint', 'arena']:
            continue
        docs = []
        for boundary in ['before', 'after']:
            raw = (directory / 'personal-checkpoints' / (row[boundary]['sha256'] + '.state')).read_bytes()
            assert hashlib.sha256(raw).hexdigest() == row[boundary]['sha256']
            docs.append(decode(raw, row['owner'], row['domain']))
        before, after = docs
        expected = copy.deepcopy(before)
        if row['domain'] == 'program':
            next(node for node in expected['nodes'] if node['id'] == 'node_1')['parameters']['value'] = str(row['ordinal'] + 1)
        elif row['domain'] == 'blueprint':
            core = next(c for c in expected['components'] if c['type'] == 'genesis:core')
            core['rotation'] = (core['rotation'] + 1) % 4
        else:
            expected['metadata']['version'] = f"1.0.{row['ordinal']}"
        expected['metadata']['hash'] = after['metadata']['hash']
        assert expected == after, (row['owner'], row['domain'], row['ordinal'])
        count += 1
    return count


if __name__ == '__main__':
    import sys
    print(json.dumps(dict(document_transitions=audit(sys.argv[1]), passed=True)))
