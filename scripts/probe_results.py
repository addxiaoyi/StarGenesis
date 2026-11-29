"""Distinguish an expected CLI rejection from an infrastructure failure."""
from __future__ import annotations

import subprocess


def require_result(result: subprocess.CompletedProcess[str], expected_failure: str | None = None) -> None:
    if expected_failure is None:
        if result.returncode != 0:
            raise RuntimeError(f"Probe failed with exit code {result.returncode}:\n{result.stdout or ''}{result.stderr or ''}")
    elif result.returncode != 1 or expected_failure not in (result.stderr or '').splitlines():
        raise RuntimeError(
            f"Probe did not report the expected rejection ({expected_failure}); "
            f"exit code {result.returncode}:\n{result.stdout or ''}{result.stderr or ''}"
        )
