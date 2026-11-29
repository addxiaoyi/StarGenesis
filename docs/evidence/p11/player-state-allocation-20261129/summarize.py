import json, statistics
from run import WORK

plan = json.loads((WORK / 'measurement-plan.json').read_text())
summary = []
for size in plan['field_bytes']:
    groups = {}
    for label in ['baseline', 'java21']:
        groups[label] = {operation: {metric: [] for metric in ['ns', 'bytes']} for operation in ['encode', 'decode']}
        for pair in range(3):
            values = [json.loads(line) for line in (WORK / f'pair-{pair}-{size}-{label}.log').read_text().splitlines()][1:]
            for operation in groups[label]:
                samples = [value for value in values if value['operation'] == operation]
                assert len(samples) == 5
                for metric in ['ns', 'bytes']:
                    groups[label][operation][metric].append(statistics.median(value[metric + '_per_op'] for value in samples))
    for operation in ['encode', 'decode']:
        row = {'field_bytes': size, 'operation': operation}
        for metric in ['ns', 'bytes']:
            before = statistics.median(groups['baseline'][operation][metric])
            after = statistics.median(groups['java21'][operation][metric])
            row[metric] = {'baseline': before, 'candidate': after, 'reduction_percent': (before - after) / before * 100,
                           'baseline_pairs': groups['baseline'][operation][metric], 'candidate_pairs': groups['java21'][operation][metric]}
        summary.append(row)
with (WORK / 'performance-summary.json').open('x') as out: json.dump(summary, out, indent=2); out.write('\n')
for row in summary:
    print(row['field_bytes'], row['operation'], 'allocation reduction', round(row['bytes']['reduction_percent'], 1),
          'time reduction', round(row['ns']['reduction_percent'], 1), flush=True)
