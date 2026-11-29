"""Verify the independent reviewer rejects forged transactions with fresh outer hashes."""
import copy
import hashlib
import json
from pathlib import Path
import shutil
import sys
import tempfile

from audit_personal_records import audit

source = Path(sys.argv[1])
workload = json.loads(Path(sys.argv[2]).read_text())['workload']
original_rows = [json.loads(line) for line in (source / workload['journal']).read_text().splitlines()]
mutations = {
    'wrong_ordinal': lambda rows: next(row for row in rows if row['stage'] == 'transaction').update(ordinal=2),
    'wrong_expectation': lambda rows: next(row for row in rows if row['stage'] == 'transaction').update(expected={'tick': 9999}),
    'wrong_ui': lambda rows: next(row for row in rows if row['stage'] == 'transaction' and row['domain'] == 'laboratory')['view'].__setitem__(52, '逻辑 tick 999位置'),
    'missing_transaction': lambda rows: rows.pop(next(i for i, row in enumerate(rows) if row['stage'] == 'transaction')),
    'changed_previous_record': lambda rows: next(row for row in rows if row['stage'] == 'transaction').update(before=next(row['after'] for row in rows if row['stage'] == 'transaction')),
    'wrong_actor': lambda rows: next(row for row in rows if row['stage'] == 'transaction').update(actor=99),
}
outcomes = {}
with tempfile.TemporaryDirectory(prefix='stargenesis-personal-review-') as temp:
    directory = Path(temp)
    shutil.copytree(source / workload['checkpoints'], directory / workload['checkpoints'])
    shutil.copytree(source / 'plugins/StarGenesis/player-state', directory / 'plugins/StarGenesis/player-state')
    shutil.copy2(source / workload['journal'], directory / workload['journal'])
    assert audit(directory, workload)['transactions'] == workload['transactions']
    for label, mutate in mutations.items():
        rows = copy.deepcopy(original_rows); current = copy.deepcopy(workload); mutate(rows)
        data = ('\n'.join(json.dumps(row, ensure_ascii=False) for row in rows) + '\n').encode()
        (directory / workload['journal']).write_bytes(data)
        current['journal_sha256'] = hashlib.sha256(data).hexdigest()
        try:
            audit(directory, current)
        except (AssertionError, KeyError, IndexError, ValueError):
            outcomes[label] = 'rejected'
        else:
            raise AssertionError(label + ' accepted')
    shutil.copy2(source / workload['journal'], directory / workload['journal'])
    final = next((directory / 'plugins/StarGenesis/player-state').glob('*/*.state'))
    final.write_bytes(final.read_bytes()[:-1] + b'\xff')
    try:
        audit(directory, workload)
    except AssertionError:
        outcomes['final_record_mismatch'] = 'rejected'
    else:
        raise AssertionError('changed final record accepted')
print(json.dumps(dict(checks=outcomes, passed=all(v == 'rejected' for v in outcomes.values())), indent=2))
