import json
from pathlib import Path
import sys
import matplotlib
matplotlib.use('Agg')
import matplotlib.pyplot as plt

base = Path(sys.argv[1]).resolve()
fig, axes = plt.subplots(2, 2, figsize=(12, 7), sharey=True, constrained_layout=True)
labels = ['folia-default-check', 'folia-reserve20-pilot', 'paper-reserve20', 'folia-reserve20']
for ax, label in zip(axes.flat, labels):
    raw = json.loads((base / (label + '.json')).read_text())
    review = json.loads((base / (label + '-metrics.json')).read_text())
    samples = [(s['elapsed_seconds'] / 60, s['heap_used_bytes'] / 1048576) for s in raw['samples'] if s.get('heap_used_bytes') is not None]
    events = review['gc']['events']
    ax.plot([p[0] for p in samples], [p[1] for p in samples], color='#2459a6', linewidth=1, marker='.', markersize=3, label='Periodic samples (15 s)')
    ax.scatter([e['elapsed_seconds'] / 60 for e in events], [e['before_mib_rounded'] for e in events],
               color='#bb492d', marker='x', s=9, label='Before GC (rounded MiB)')
    ax.scatter([e['elapsed_seconds'] / 60 for e in events], [e['after_mib_rounded'] for e in events],
               color='#25846e', s=7, alpha=.6, label='After GC (rounded MiB)')
    ax.axhline(480, color='#8d1c32', linestyle='--', linewidth=1, label='480 MiB limit')
    ax.set_title(f'{label} · {raw["measured_duration_seconds"]} s · {raw["workload"]["transactions"]:,} transactions', fontsize=10, loc='left')
    ax.set_xlim(0, raw['measured_duration_seconds'] / 60 + .05); ax.set_ylim(200, 510)
    ax.set_xlabel('Measured workload (minutes)'); ax.set_ylabel('Used heap (MiB)'); ax.grid(alpha=.2)
axes[0, 0].legend(fontsize=8, loc='lower left')
fig.suptitle('Six personal storage domains · four offline clients · shared host\nFrozen Java 21 plugin d8cd595b… · fixed 512 MiB maximum heap', fontsize=12)
for suffix in ['png', 'svg']: fig.savefig(base / ('heap-observations.' + suffix), dpi=150)
plt.close(fig)
print('Saved heap-observations.png and .svg')
