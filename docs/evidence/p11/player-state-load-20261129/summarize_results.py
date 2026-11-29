import json
import statistics
from pathlib import Path


def measurement_summary(base):
    base = Path(base); read = lambda name: json.loads((base/name).read_text())
    plan = read('measurement-plan.json'); groups = {}
    for pair, order in enumerate(plan['order']):
        for count in plan['fields']:
            for label in order:
                name = f'pair-{pair}-fields-{count}-{label}'
                assert read(name+'-command.json')['exit_code'] == 0
                rows = [json.loads(line) for line in (base/(name+'.log')).read_text().splitlines()]
                header, *samples, footer = rows
                assert header['fields'] == count and header['field_bytes'] == 256 and header['rounds'] == 5
                assert header['warmup_ms'] == plan['warmup_ms'] and header['sample_ms'] == plan['sample_ms']
                assert footer == dict(verified_file_unchanged=True, legacy_reads_during_measurement=0)
                assert len(samples) == 15
                operations = {}
                for sample in samples:
                    assert sample['iterations'] >= 20 and sample['warmup_iterations'] >= 20
                    assert sample['allocated_bytes'] >= 0 and sample['elapsed_ns'] >= plan['sample_ms'] * 1000000
                    assert sample['bytes_per_op'] == sample['allocated_bytes'] / sample['iterations']
                    assert sample['ns_per_op'] == sample['elapsed_ns'] / sample['iterations']
                    operations.setdefault(sample['operation'], []).append(sample)
                assert set(operations) == {'read-player','read-snapshot','read-all'}
                for operation, values in operations.items():
                    assert [value['round'] for value in values] == list(range(5))
                    groups.setdefault((count,operation), {}).setdefault(label, []).append(dict(pair=pair,
                        bytes_per_op=statistics.median(value['bytes_per_op'] for value in values),
                        ns_per_op=statistics.median(value['ns_per_op'] for value in values)))
    result = []
    for (count, operation), labels in sorted(groups.items()):
        assert all(len(value) == 3 for value in labels.values())
        medians = {label:{metric:statistics.median(row[metric] for row in values)
                         for metric in ['bytes_per_op','ns_per_op']} for label, values in labels.items()}
        reductions = {metric:(1-medians['java21'][metric]/medians['baseline'][metric])*100
                      for metric in ['bytes_per_op','ns_per_op']}
        paired = [{metric:(1-labels['java21'][i][metric]/labels['baseline'][i][metric])*100
                   for metric in ['bytes_per_op','ns_per_op']} for i in range(3)]
        result.append(dict(fields=count,operation=operation,medians=medians,reduction_percent=reductions,
                           paired_reduction_percent=paired,jvm_medians=labels))
    return dict(jvms=18,samples=270,groups=result,
                scope='Current-thread cumulative allocation and actual file/directory-barrier elapsed time on shared host. All samples retained; medians within JVM then across three JVMs. Excludes worker scheduling and Minecraft; no peak-heap or whole-server inference.')


def runtime_summary(base):
    base = Path(base); summary = {}; transactions = {}
    for label in ['paper-personal','folia-personal']:
        raw = json.loads((base/(label+'.json')).read_text()); records = json.loads((base/(label+'-records.json')).read_text())
        assert raw['lifecycle'] == 'completed' and raw['server_exit']['code'] == 0
        assert not raw.get('error') and not raw.get('cleanup_errors')
        metrics = json.loads((base/(label+'-metrics.json')).read_text())
        summary[label] = dict(transactions=records['transactions'],checkpoints=records['checkpoints'],
            duration_milliseconds=raw['measured_duration_milliseconds'],periodic_peak_mib=metrics['statistics']['heap_used_mib']['max'],
            gc_peak_mib=raw['gc_heap_gate']['maximum_before_mib_rounded'],periodic_gate=raw['performance_gate']['passed'],
            gc_gate=raw['gc_heap_gate']['passed'],normal_exit=True)
        rows = [json.loads(line) for line in (base/label/'personal-transactions.jsonl').read_text().splitlines()]
        transactions[label] = {(r['owner'],r['domain'],r['ordinal']):r['after']['sha256'] for r in rows if r['stage']=='transaction'}
    common = transactions['paper-personal'].keys() & transactions['folia-personal'].keys()
    assert common and all(transactions['paper-personal'][key] == transactions['folia-personal'][key] for key in common)
    return dict(runs=summary,common_transactions_identical=len(common))


if __name__ == '__main__':
    from run import WORK
    for name, result in [('measurements',measurement_summary(WORK)),('runtime',runtime_summary(WORK))]:
        (WORK/(name+'-summary.json')).write_text(json.dumps(result, indent=2)+'\n')
        print(json.dumps({name:result}), flush=True)
