import json
import re
from pathlib import Path

work = Path(__file__).resolve().parent
for kind in ['paper', 'folia']:
    label = kind + '-default'
    path = work / (label + '.json')
    if not path.exists():
        continue
    raw = json.loads(path.read_text())
    samples = raw.get('samples', [])
    journal = work / label / 'personal-transactions.jsonl'
    transactions = 0
    if journal.exists():
        with journal.open() as source:
            for line in source:
                if '"stage":"transaction"' in line:
                    transactions += 1
    heap = [s['heap_used_bytes'] / 1048576 for s in samples if s.get('heap_used_bytes') is not None]
    peak = None
    gc_path = work / label / 'benchmark-gc.log'
    if gc_path.exists() and raw.get('benchmark_started_at'):
        start = raw['benchmark_started_at'][:19]
        peaks = [int(m.group(2)) for m in re.finditer(r'^\[([^]]+)\].*?GC\(\d+\) Pause .*? (\d+)M->\d+M\(\d+M\)', gc_path.read_text(), re.M)
                 if m.group(1)[:19] >= start]
        peak = max(peaks, default=None)
    print(json.dumps(dict(profile=label, lifecycle=raw['lifecycle'], seconds=raw.get('measured_duration_seconds'),
                         transactions=transactions, samples=len(samples), heap_peak_mib=max(heap, default=None),
                         gc_peak_mib=peak, error=raw.get('error'), passed=raw.get('passed')), ensure_ascii=False))
