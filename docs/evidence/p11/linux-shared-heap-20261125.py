"""Plot only completed, archived benchmark observations."""
import json
from pathlib import Path
import matplotlib
matplotlib.use('Agg')
import matplotlib.pyplot as plt

root = Path(__file__).resolve().parent
profiles = [
    ('Paper, default G1', root / 'linux-shared-long-20261125/paper.json', '#3269a8', 'o'),
    ('Folia, default G1', root / 'linux-shared-long-20261125/folia.json', '#c95b18', 's'),
    ('Folia, G1 reserve 20% + GC log', root / 'linux-shared-g1-reserve20-20261125/folia.json', '#148266', '^'),
]
plt.rcParams.update({'font.family': 'DejaVu Sans', 'font.size': 10})
fig, ax = plt.subplots(figsize=(10.5, 5.6))
fig.patch.set_facecolor('white')
for label, file, color, marker in profiles:
    result = json.loads(file.read_text())
    assert result['lifecycle'] == 'completed'
    assert result['measured_duration_seconds'] >= 1800
    samples = [s for s in result['samples'] if s['heap_used_bytes'] is not None]
    x = [s['elapsed_seconds'] / 60 for s in samples]
    y = [s['heap_used_bytes'] / 1048576 for s in samples]
    ax.plot(x, y, label=f'{label} (peak {max(y):.1f} MiB)', color=color,
            marker=marker, markersize=4, linewidth=1.1, alpha=.95)
    if max(y) > 480:
        peak = y.index(max(y))
        ax.annotate(f'{max(y):.1f} MiB at {x[peak]:.2f} min', (x[peak], y[peak]),
                    xytext=(x[peak]-5, 405), arrowprops={'arrowstyle': '->', 'color': color},
                    color=color, fontsize=9, bbox={'facecolor': 'white', 'edgecolor': 'none', 'alpha': .9})
ax.axhline(480, linestyle='--', color='#b2182b', linewidth=1.1)
ax.text(29.8, 486, 'Gate: 480 MiB', color='#b2182b', ha='right', fontsize=9)
ax.set(xlim=(0, 30), ylim=(0, 530), xlabel='Measured workload time (minutes)', ylabel='Observed JVM heap (MiB)')
ax.set_xticks(range(0, 31, 5))
ax.set_yticks([0, 128, 256, 384, 512])
ax.grid(color='#dce1e6', linewidth=.6)
ax.spines[['top', 'right']].set_visible(False)
ax.legend(loc='lower left', framealpha=.95, fontsize=9)
fig.suptitle('StarGenesis: 30-minute shared-host heap observations', x=.08, ha='left', fontsize=15)
fig.text(.08, .925, '2026-11-25  |  Four offline clients  |  Xmx512M  |  No forced garbage collection', fontsize=10, color='#4c5661')
fig.text(.08, .035, 'Periodic samples do not capture continuous peaks. Sequential shared-host runs are not a controlled profile comparison.',
         fontsize=8.5, color='#4c5661')
fig.subplots_adjust(left=.08, right=.98, bottom=.15, top=.87)
output = root / 'linux-shared-heap-20261125.png'
fig.savefig(output, dpi=170, metadata={'Title': 'StarGenesis P11 shared-host heap observations',
                                    'Description': 'Derived from the three completed 30-minute result JSON files named in docs/P11_BENCHMARKS.md.'})
print(output)
