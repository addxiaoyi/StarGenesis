"""Reconstruct synthetic SDK callback and grant histories from the original server log."""
from pathlib import Path
import re


def review(directory, raw):
    directory = Path(directory)
    log = (directory / 'server.log').read_text()
    parts = re.split(r'^--- case ([a-z-]+) ---$', log, flags=re.M)
    assert not parts[0].strip()
    segments = dict(zip(parts[1::2], parts[2::2]))
    initial = {
        'disabled': (0, 0, None),
        'wrong-hash': (0, 0, 'ADAPTER_NOT_VERIFIED'),
        'wrong-version': (0, 0, 'VERSION_NOT_AUDITED'),
        'wrong-api': (0, 0, 'ADAPTER_NOT_VERIFIED'),
        'wrong-id': (0, 0, 'ADAPTER_NOT_VERIFIED'),
        'duplicate': (0, 0, 'ADAPTER_NOT_VERIFIED'),
        'throw-adapter': (1, 0, 'ADAPTER_NOT_VERIFIED'),
        'throw-verify': (1, 1, 'ADAPTER_FAILED:IllegalStateException'),
        'overclaim': (1, 1, 'UNDECLARED_CAPABILITY_REJECTED'),
        'normal': (1, 1, 'ACTIVE'),
        'throw-close': (1, 1, 'ACTIVE'),
        'late-register': (0, 0, 'ADAPTER_NOT_VERIFIED'),
        'dynamic-duplicate': (1, 1, 'ACTIVE'),
        'dynamic-replacement': (1, 1, 'ACTIVE'),
        'dynamic-limit': (1, 1, 'ACTIVE'),
        'throw-close-service': (1, 1, 'ACTIVE'),
        'normal-after-restarts': (1, 1, 'ACTIVE'),
    }
    assert list(segments) == list(initial) == [r['case'] for r in raw['lifecycles']]
    assert len(parts) == 35
    histories = {}
    for name, segment in segments.items():
        created, verified, reason = initial[name]
        counts = [(created, verified, 0)]
        reasons = [] if reason is None else [reason]
        mutations = []
        final = (created, verified, verified)
        if name in ['normal', 'throw-close']:
            reasons.append('PLUGIN_DISABLED')
        elif name in ['late-register', 'dynamic-duplicate', 'dynamic-replacement',
                      'dynamic-limit', 'throw-close-service']:
            if name == 'late-register':
                mutations.append('register'); counts.append((1, 1, 0)); reasons.append('ACTIVE')
            elif name == 'dynamic-replacement':
                mutations.append('replace'); counts.append((2, 2, 1)); reasons.append('ACTIVE')
            elif name in ['dynamic-duplicate', 'dynamic-limit']:
                mutations.append('register' if name == 'dynamic-duplicate' else 'overflow')
                counts.append((1, 1, 1)); reasons.append('ADAPTER_NOT_VERIFIED')
            n = 2 if name == 'dynamic-replacement' else 1
            mutations.extend(['unregister', 'register'])
            counts.extend([(n, n, n), (n + 1, n + 1, n)])
            reasons.extend(['ADAPTER_NOT_VERIFIED', 'ACTIVE'])
            final = (n + 1, n + 1, n + 1)
        observed_counts = [tuple(map(int, row)) for row in re.findall(
            r'SGSDK STATS created=(\d+) verified=(\d+) closed=(\d+)', segment)]
        assert observed_counts == counts, (name, observed_counts, counts)
        disabled = [tuple(map(int, row)) for row in re.findall(
            r'SGSDK DISABLED created=(\d+) verified=(\d+) closed=(\d+)', segment)]
        assert disabled == [final], (name, disabled, final)
        assert re.findall(r'SGSDK MUTATION ([a-z]+)', segment) == mutations
        for event, total in zip(['CREATE', 'VERIFY', 'CLOSE'], final):
            assert list(map(int, re.findall(r'SGSDK ' + event + r' (\d+)', segment))) == list(range(1, total + 1)), (name, event)
        status_lines = [line for line in segment.splitlines()
                        if re.search(r'INFO\]: IntegrationStatus\[id=extension.fixture,', line)]
        observed_reasons = [re.search(r', reason=([^,]+),', line).group(1) for line in status_lines]
        if name in ['normal', 'throw-close']:
            assert len(observed_reasons) == 2 and observed_reasons[1] in ['PLUGIN_DISABLED', 'ADAPTER_NOT_VERIFIED']
            reasons[1] = observed_reasons[1]
        assert observed_reasons == reasons, (name, observed_reasons, reasons)
        for line, state in zip(status_lines, reasons):
            active = str(state == 'ACTIVE').lower()
            assert f'capabilities={{fixture.read={active}}},' in line
            assert f'apiVerified={active}, paperVerified={active},' in line
            digest = '0' * 64 if name == 'wrong-hash' else raw['provider_sha256']
            assert f'sourceRevision={digest},' in line
        mode = 'normal' if name in ['disabled', 'wrong-hash', 'wrong-version', 'normal-after-restarts'] else name
        assert segment.count('SGSDK ENABLE mode=' + mode + '\n') == 1
        assert sum('StarGenesis ready |' in line and 'real-settlement=disabled' in line
                   for line in segment.splitlines()) == 1
        errors = [line for line in segment.splitlines() if 'Integration adapter cleanup failed:' in line]
        assert len(errors) == {'throw-close': 1, 'throw-close-service': 2}.get(name, 0), (name, errors)
        assert 'Stopping server' in segment
        assert 'Could not pass event' not in segment and 'Unhandled exception executing command' not in segment
        histories[name] = {'stats': [list(v) for v in counts], 'capability_reasons': reasons,
                           'service_mutations': mutations, 'final_callbacks': list(final),
                           'reported_cleanup_errors': len(errors)}
    return {'cases': len(histories), 'histories': histories,
            'stats_observations': sum(len(v['stats']) for v in histories.values()),
            'capability_observations': sum(len(v['capability_reasons']) for v in histories.values()),
            'callback_totals': {key: sum(v['final_callbacks'][i] for v in histories.values())
                                for i, key in enumerate(['created', 'verified', 'closed'])},
            'scope': 'Original console logs and trusted synthetic provider counters; no independent publisher, sandbox, real settlement or human acceptance.'}
