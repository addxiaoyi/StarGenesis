"""Plot unchanged periodic and GC heap observations from both completed profiles."""
import json
from pathlib import Path
import sys

import matplotlib
matplotlib.use('Agg')
import matplotlib.pyplot as plt

base = Path(sys.argv[1]).resolve()
fig, axes = plt.subplots(2, 1, figsize=(10, 7), sharex=True, sharey=True, constrained_layout=True)
for ax, kind in zip(axes, ['paper', 'folia']):
    raw = json.loads((base / (kind + '-default.json')).read_text())
    review = json.loads((base / (kind + '-default-metrics.json')).read_text())
    points = [(s['elapsed_seconds'] / 60, s['heap_used_bytes'] / 1048576) for s in raw['samples'] if s.get('heap_used_bytes') is not None]
    events = review['gc']['events']
    ax.plot([p[0] for p in points], [p[1] for p in points], color='#2459a6', linewidth=1, marker='.', markersize=3,
            label='Periodic heap samples (15 s)')
    ax.scatter([e['elapsed_seconds'] / 60 for e in events], [e['before_mib_rounded'] for e in events],
               color='#bb492d', s=8, marker='x', label='Before GC (rounded MiB)')
    ax.scatter([e['elapsed_seconds'] / 60 for e in events], [e['after_mib_rounded'] for e in events],
               color='#25846e', s=6, alpha=.5, label='After GC (rounded MiB)')
    ax.axhline(480, color='#8d1c32', linestyle='--', linewidth=1, label='480 MiB limit')
    ax.set_title(f'{kind.title()} default G1 · {raw["workload"]["transactions"]:,} transactions · {raw["measured_duration_seconds"]} s', loc='left')
    ax.set_ylabel('Used heap (MiB)'); ax.grid(alpha=.2)
    ax.set_xlim(0, 30.1); ax.set_ylim(200, 510)
axes[0].legend(loc='lower left', fontsize=8, ncol=2)
axes[1].set_xlabel('Measured workload duration (minutes)')
fig.suptitle('Personal storage workload · four offline clients · shared host\nFrozen Java 21 plugin 1b5bc2e7… · 512 MiB heap', fontsize=12)
for suffix in ['png', 'svg']:
    fig.savefig(base / ('heap-observations.' + suffix), dpi=160)
plt.close(fig)
print('Saved heap-observations.png and heap-observations.svg')
