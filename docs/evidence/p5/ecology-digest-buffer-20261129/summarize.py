import json
import statistics
from run import WORK

plan = json.loads((WORK / 'measurement-plan.json').read_text())
assert json.loads((WORK / 'measurement-state.json').read_text())['lifecycle'] == 'completed'
runs = []
for pair, labels in enumerate(plan['order']):
    for name in plan['inputs']:
        for label in labels:
            key = f'pair-{pair}-{name}-{label}'
            rows = [json.loads(line) for line in (WORK / (key + '.log')).read_text().splitlines()]
            header, samples = rows[0], rows[1:]
            assert header['input_sha256'] == plan['input_hashes'][name]
            assert header['warmup_ms'] == plan['warmup_ms'] and header['sample_ms'] == plan['sample_ms']
            operations = sorted({row['operation'] for row in samples})
            for operation in operations:
                selected = [row for row in samples if row['operation'] == operation]
                assert [row['round'] for row in selected] == list(range(5))
                assert all(row['warmup_iterations'] >= 300 and row['iterations'] >= 50
                           and row['elapsed_ns'] >= plan['sample_ms'] * 1_000_000 for row in selected)
                runs.append(dict(pair=pair, input=name, artifact=label, operation=operation,
                    bytes_per_op=statistics.median(row['bytes_per_op'] for row in selected),
                    ns_per_op=statistics.median(row['ns_per_op'] for row in selected)))
groups = []
for name, operation in sorted({(row['input'], row['operation']) for row in runs}):
    values = {label:[row for row in runs if row['input'] == name and row['operation'] == operation
                     and row['artifact'] == label] for label in ['baseline', 'java21']}
    assert all(len(rows) == 3 for rows in values.values())
    before = {metric:statistics.median(row[metric] for row in values['baseline']) for metric in ['bytes_per_op', 'ns_per_op']}
    after = {metric:statistics.median(row[metric] for row in values['java21']) for metric in before}
    pairs = [dict(pair=pair, **{metric + '_reduction_percent':100 * (1 - values['java21'][pair][metric]
                    / values['baseline'][pair][metric]) for metric in before}) for pair in range(3)]
    groups.append(dict(input=name, operation=operation, baseline=before, candidate=after, pairs=pairs,
        reductions_percent={metric:100 * (1 - after[metric] / before[metric]) for metric in before}))
result = dict(fresh_jvms=18, runs=runs, groups=groups,
    scope='Thread allocation counters and elapsed time for real ecology hash/recovery/step/save operations. Shared host; all JVM pairs retained. Not retained heap, server timing, leak or target-hardware acceptance.')
(WORK / 'measurement-summary.json').write_text(json.dumps(result, indent=2) + '\n')
print(json.dumps(groups, indent=2))
