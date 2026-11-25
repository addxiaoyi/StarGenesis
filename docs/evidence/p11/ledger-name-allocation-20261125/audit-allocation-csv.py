"""Recompute the sanitized allocation summary without JFR or the original host."""
import argparse
import collections
import csv
import datetime
import gzip
import hashlib
import json
from pathlib import Path


def audit(csv_path, analysis_path, result_path):
    report = json.loads(analysis_path.read_text())
    raw = json.loads(result_path.read_text())
    assert hashlib.sha256(csv_path.read_bytes()).hexdigest() == report['csv_sha256']
    assert hashlib.sha256(result_path.read_bytes()).hexdigest() == report['result_sha256']
    assert raw['plugin_jar_sha256'] == report['plugin_sha256']
    assert report['diagnostic_only'] is True and report['printed_stack_depth'] == 128
    start = datetime.datetime.fromisoformat(report['measurement_start'])
    end = datetime.datetime.fromisoformat(report['measurement_end'])
    assert start == datetime.datetime.fromisoformat(raw['benchmark_started_at'].replace('Z', '+00:00'))
    assert (end - start).total_seconds() == raw['measured_duration_seconds'] == 300
    assert report['workload'] == raw['workload']
    assert raw['workload'] == dict(connected_clients=4, status_commands=600, advance_commands=150,
                                   simulated_ticks=15000, total_client_commands=759)
    assert raw['lifecycle'] == 'completed' and raw['server_exit']['code'] == 0
    assert not raw.get('error') and not raw['cleanup_errors']
    weight = collections.Counter()
    count = collections.Counter()
    total = plugin_total = samples = truncated = 0
    with gzip.open(csv_path, 'rt', newline='') as stream:
        reader = csv.DictReader(stream)
        assert reader.fieldnames == ['start_time', 'weight_bytes', 'object_class', 'thread',
                                     'first_plugin_frame', 'stack_truncated', 'method_frames']
        for row in reader:
            at = datetime.datetime.fromisoformat(row['start_time'].replace('Z', '+00:00'))
            assert start <= at <= end
            frames = row['method_frames'].split('|')
            first = next((frame for frame in frames if frame.startswith('dev.stargenesis.')), '')
            assert first == row['first_plugin_frame']
            amount = int(row['weight_bytes'])
            assert amount > 0
            samples += 1
            total += amount
            if first:
                weight[first] += amount
                count[first] += 1
                plugin_total += amount
            assert row['stack_truncated'] in ['True', 'False']
            truncated += row['stack_truncated'] == 'True'
    assert samples == report['sample_count'] and truncated == report['stack_truncated_samples']
    assert total == report['sampled_weight_bytes']
    assert plugin_total == report['sampled_plugin_frame_weight_bytes']
    assert plugin_total / total == report['sampled_plugin_frame_weight_fraction']
    assert weight['dev.stargenesis.sim.ConservingResourceLedger.validateName'] == report['ledger_name_validation_weight_bytes']
    assert {entry['method']: (entry['samples'], entry['weight_bytes']) for entry in report['plugin_frames']} == {
        method: (count[method], amount) for method, amount in weight.items()
    }
    return {'consistent': True, 'plugin_sha256': report['plugin_sha256'], 'samples': samples,
            'sampled_weight_bytes': total, 'sampled_plugin_frame_weight_bytes': plugin_total,
            'ledger_name_validation_weight_bytes': report['ledger_name_validation_weight_bytes'],
            'scope': 'Checks the sanitized CSV and its summary against the supplied result. '
                     'Does not authenticate the unarchived recording or certify performance.'}


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--csv', type=Path, required=True)
    parser.add_argument('--analysis', type=Path, required=True)
    parser.add_argument('--result', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    result = audit(args.csv, args.analysis, args.result)
    with args.output.open('x') as stream:
        json.dump(result, stream, indent=2)
        stream.write('\n')
    print(json.dumps(result))
