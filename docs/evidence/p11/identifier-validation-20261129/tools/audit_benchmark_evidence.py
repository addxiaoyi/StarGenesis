"""Independently check saved P11 samples/limits and optional HotSpot GC observations.

This reads explicit local files and starts no servers. A consistent recorded failure
is a successful audit, not a performance pass. Stdlib only; Python 3.12+ recommended.
"""
import argparse
from datetime import datetime, timedelta
import hashlib
import json
import math
from pathlib import Path
import re


LIMITS = {
    "minimumTpsP50": 19,
    "maximumTickDurationP95Milliseconds": 50,
    "minimumAvailableMemoryMebibytes": 1024,
    "maximumRssMebibytes": 1536,
    "maximumHeapUsedMebibytes": 480,
    "minimumMetricSampleCoverage": 0.8,
    "minimumHeapSampleCoverage": 0.8,
}
FIELDS = {
    "tps": ("tps", 1),
    "tick_duration_mean_ms": ("tick_duration_mean_ms", 1),
    "tick_duration_median_ms": ("tick_duration_median_ms", 1),
    "tick_duration_p95_ms": ("tick_duration_p95_ms", 1),
    "tick_duration_max_ms": ("tick_duration_max_ms", 1),
    "cpu_percent_of_one_core": ("cpu_percent_of_one_core", 1),
    "available_memory_mib": ("available_memory_bytes", 2**20),
    "rss_mib": ("rss_bytes", 2**20),
    "private_mib": ("private_bytes", 2**20),
    "heap_used_mib": ("heap_used_bytes", 2**20),
}
GC_EVENT = re.compile(
    r"^\[([^]]+)\].*?GC\((\d+)\) (Pause .+?) (\d+)M->(\d+)M\((\d+)M\) (\d+(?:\.\d+)?)ms$"
)
GC_SUMMARY = re.compile(r"^\[([^]]+)\].*\[gc\s*\]\s+GC\([^)]*\) Pause ")


def finite(value):
    return type(value) in (int, float) and math.isfinite(value)


def distribution(values):
    ordered = sorted(values)
    count = len(ordered)
    if not count:
        return dict(count=0, min=None, mean=None, p50=None, p95=None, max=None)
    return dict(count=count, min=ordered[0], mean=sum(values) / count,
                p50=ordered[math.ceil(count * .5) - 1],
                p95=ordered[math.ceil(count * .95) - 1], max=ordered[-1])


def timestamp(value):
    if not isinstance(value, str):
        raise ValueError("Evidence timestamps must be strings")
    result = datetime.fromisoformat(value.replace("Z", "+00:00"))
    if result.tzinfo is None:
        raise ValueError("Evidence timestamps must include a time zone")
    return result


def gc_observations(lines, begin, duration):
    start = timestamp(begin)
    end = start + timedelta(seconds=duration)
    events = []
    seen = set()
    for line in lines:
        candidate = GC_SUMMARY.match(line)
        if candidate is None or not start <= timestamp(candidate[1]) <= end:
            continue
        match = GC_EVENT.match(line.rstrip())
        if match is None:
            raise ValueError("Malformed GC heap summary in the measured window")
        identity = (int(match[2]), match[3])
        values = [int(match[index]) for index in [2, 4, 5, 6]]
        if (any(value > 2**53 - 1 for value in values) or values[3] <= 0
                or values[1] > values[3] or values[2] > values[3] or not math.isfinite(float(match[7]))):
            raise ValueError("Invalid GC heap values in the measured window")
        if identity in seen:
            raise ValueError("Duplicated GC summary in the measured window")
        seen.add(identity)
        events.append({"gc_id": int(match[2]), "elapsed_seconds": (timestamp(match[1]) - start).total_seconds(),
                       "type": match[3], "before_mib_rounded": int(match[4]),
                       "after_mib_rounded": int(match[5]), "capacity_mib_rounded": int(match[6]),
                       "pause_ms": float(match[7])})
    return {"collection_summaries": len(events),
            "full_collections": sum("Pause Full" in event["type"] for event in events),
            "maximum_before_mib_rounded": max((event["before_mib_rounded"] for event in events), default=None),
            "pause_ms": distribution([event["pause_ms"] for event in events]), "events": events,
            "scope": "Measured workload only; HotSpot MiB values are rounded. GC observations supplement periodic heap samples."}


def audit(raw, gc_lines=None, expected_plugin=None):
    if not isinstance(raw, dict):
        raise ValueError("Benchmark result must be an object")
    issues = []
    version = raw.get("benchmark_format_version", 1)
    if type(version) is not int or version not in [1, 2, 3]:
        raise ValueError("Unsupported benchmark format version")
    if version == 1 and "gc_heap_gate" in raw:
        issues.append("gc_heap_gate: requires benchmark format version 2")
    if version < 3 and any(field in raw for field in [
            "benchmark_finished_at", "cleanup_started_at", "measured_duration_milliseconds"]):
        issues.append("measurement_window: exact endpoints require benchmark format version 3")

    def compare(path, expected, actual):
        if isinstance(expected, dict) and isinstance(actual, dict):
            if expected.keys() != actual.keys():
                issues.append(f"{path}: unexpected or missing fields")
            for key in expected:
                if key in actual:
                    compare(f"{path}.{key}", expected[key], actual[key])
        elif finite(expected) and finite(actual):
            if not math.isclose(expected, actual, rel_tol=1e-12, abs_tol=1e-9):
                issues.append(f"{path}: expected {expected!r}, recorded {actual!r}")
        elif type(expected) is not type(actual) or expected != actual:
            issues.append(f"{path}: expected {expected!r}, recorded {actual!r}")

    if raw.get("lifecycle") != "completed":
        issues.append("lifecycle: the benchmark has not completed")
    duration = raw["requested_duration_seconds"]
    interval = raw["sample_interval_seconds"]
    heap_interval = raw["memory_sample_interval_seconds"]
    measured = raw.get("measured_duration_seconds", 0)
    if any(not finite(value) or value <= 0 for value in [duration, interval, heap_interval]):
        raise ValueError("Duration and sampling intervals must be positive finite numbers")
    if not finite(measured) or measured < 0:
        raise ValueError("Measured duration must be a nonnegative finite number")
    if version == 3:
        milliseconds = raw.get("measured_duration_milliseconds")
        if type(milliseconds) is not int or not 0 <= milliseconds <= 2**53 - 1:
            raise ValueError("Measured milliseconds must be a nonnegative safe integer")
        endpoints = []
        for field in ["benchmark_started_at", "benchmark_finished_at", "cleanup_started_at"]:
            value = raw.get(field)
            if not isinstance(value, str) or not re.fullmatch(r"\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}Z", value):
                raise ValueError(f"{field}: expected an exact UTC millisecond timestamp")
            endpoints.append(timestamp(value))
        begin, end, cleanup = endpoints
        if end < begin or end - begin != timedelta(milliseconds=milliseconds):
            issues.append("measurement_window: endpoints differ from measured milliseconds")
        if end > cleanup:
            issues.append("measurement_window: workload ends after cleanup begins")
        if measured != milliseconds / 1000:
            issues.append("measured_duration_seconds: differs from measured milliseconds")
    samples = raw["samples"]
    if not isinstance(samples, list) or len(samples) > 100_000 or any(not isinstance(sample, dict) for sample in samples):
        raise ValueError("Expected at most 100,000 samples")
    previous = -1
    for sample in samples:
        elapsed = sample.get("elapsed_seconds")
        if not finite(elapsed) or elapsed < 0 or elapsed <= previous or elapsed > measured:
            issues.append("samples: elapsed times must increase within the measured workload")
            break
        previous = elapsed
    for index, sample in enumerate(samples):
        for field, _ in FIELDS.values():
            value = sample.get(field)
            if value is not None and (not finite(value) or value < 0):
                issues.append(f"samples[{index}].{field}: invalid metric")
    stats = {name: distribution([sample[field] / divisor for sample in samples if finite(sample.get(field))])
             for name, (field, divisor) in FIELDS.items()}
    compare("performance", stats, raw.get("performance"))
    tick = stats["tick_duration_p95_ms"] if stats["tick_duration_p95_ms"]["count"] else stats["tick_duration_mean_ms"]
    min_samples = max(1, math.ceil(math.floor(duration / interval) * .8))
    min_heap = max(1, math.ceil(math.floor(duration / heap_interval) * .8))
    counts = {"tps": stats["tps"]["count"], "tickDuration": tick["count"],
              "availableMemory": stats["available_memory_mib"]["count"], "rss": stats["rss_mib"]["count"]}
    checks = {
        "metric_sample_coverage": {"passed": all(value >= min_samples for value in counts.values()),
                                   "actual": counts, "minimum": min_samples},
        "heap_sample_coverage": {"passed": stats["heap_used_mib"]["count"] >= min_heap,
                                 "actual": stats["heap_used_mib"]["count"], "minimum": min_heap},
    }
    for name, value, label, limit, lower_bound in [
        ("median_tps", stats["tps"]["p50"], "actual", 19, True),
        ("tick_duration_p95_ms", tick["p95"], "actual", 50, False),
        ("available_memory_mib", stats["available_memory_mib"]["min"], "actual_minimum", 1024, True),
        ("rss_mib", stats["rss_mib"]["max"], "actual_maximum", 1536, False),
        ("heap_used_mib", stats["heap_used_mib"]["max"], "actual_maximum", 480, False),
    ]:
        checks[name] = {"passed": value is not None and (value >= limit if lower_bound else value <= limit),
                        label: value, "minimum" if lower_bound else "maximum": limit}
    checks["tick_duration_p95_ms"]["source"] = "server p95" if stats["tick_duration_p95_ms"]["count"] else "sampled MSPT mean"
    gate = {"passed": all(value["passed"] for value in checks.values()), "limits": LIMITS, "checks": checks}
    compare("performance_gate", gate, raw.get("performance_gate"))
    telemetry = stats["tps"]["count"] > 0 and tick["count"] > 0 and stats["heap_used_mib"]["count"] > 0
    compare("telemetry_complete", telemetry, raw.get("telemetry_complete"))
    workload = raw["workload"]
    diagnostics = raw.get("client_diagnostics") or {}
    if not isinstance(workload, dict) or not isinstance(diagnostics, dict) or any(not isinstance(item, dict) for item in diagnostics.values()):
        raise ValueError("Workload and client diagnostics must be objects")
    clean_clients = len(diagnostics) == 4 and all(
        item.get("events") == [{"event": "end", "reason": "benchmark complete"}]
        for item in diagnostics.values())
    server_exit = raw.get("server_exit") or {}
    if not isinstance(server_exit, dict):
        raise ValueError("Server exit must be an object or null")
    normal_exit = type(server_exit.get("code")) is int and server_exit["code"] == 0 and server_exit.get("signal") is None
    no_failure = not any(raw.get(key) for key in ["error", "cleanup_errors", "environment_conflict", "server_spawn_error"])
    workload_kind = workload.get("kind", "factory")
    if workload_kind == "personal-storage":
        rounds, transactions = workload.get("rounds"), workload.get("transactions")
        workload_complete = (type(rounds) is int and rounds >= 6
                             and type(transactions) is int and transactions == rounds * 4)
        domains = ["program", "blueprint", "laboratory", "ecology", "arena", "protocol-chips"]
        expected_domains = {domain: 0 for domain in domains}
        if type(rounds) is int and 0 <= rounds <= 100_000:
            for round_number in range(rounds):
                for actor in range(4):
                    expected_domains[domains[(round_number + actor) % 6]] += 1
        else:
            issues.append("workload.rounds: expected a bounded nonnegative integer")
        compare("workload.domains", expected_domains, workload.get("domains"))
        workload_checks = {
            "personal_rounds_at_least_360": workload_complete and rounds >= 360,
            "personal_initial_records": workload.get("prepared_records") == 24,
            "personal_six_domains": workload.get("domains") == expected_domains and all(expected_domains.values()),
        }
    elif workload_kind == "factory":
        workload_complete = workload.get("status_commands", 0) > 0 and workload.get("advance_commands", 0) > 0
        workload_checks = {
            "factory_72000_ticks": workload.get("simulated_ticks") == 72000 and workload.get("advance_commands") == 720,
            "status_queries": workload.get("status_commands", 0) >= 3500,
        }
    else:
        raise ValueError("Unknown benchmark workload")
    gc = None
    all_heap = None
    gc_gate = None
    if gc_lines is not None:
        gc = gc_observations(gc_lines, raw["benchmark_started_at"], measured)
        if not gc["collection_summaries"]:
            issues.append("gc_log: no measured-window heap summaries found")
        else:
            all_heap = checks["heap_used_mib"]["passed"] and gc["maximum_before_mib_rounded"] <= 480
    gc_required = version >= 2 and raw.get("gc_log") is not None
    if version >= 2:
        if "gc_log" not in raw or "gc_heap_gate" not in raw:
            issues.append("gc_log/gc_heap_gate: format 2+ requires explicit GC observation status")
        logging_argument = any(isinstance(arg, str) and arg.startswith("-Xlog:gc")
                               for arg in raw.get("jvm_arguments", []))
        if logging_argument != gc_required:
            issues.append("gc_log: observation status differs from the recorded JVM arguments")
        if gc_required:
            if not isinstance(raw["gc_log"], str) or not raw["gc_log"]:
                issues.append("gc_log: expected a nonempty log path or null")
            if gc is None:
                issues.append("gc_log: format 2+ requires the explicitly supplied recorded GC log")
            else:
                gc_gate = dict(passed=bool(gc["collection_summaries"]) and gc["maximum_before_mib_rounded"] <= 480,
                               maximum_heap_mib=480, collection_summaries=gc["collection_summaries"],
                               full_collections=gc["full_collections"],
                               maximum_before_mib_rounded=gc["maximum_before_mib_rounded"],
                               scope="Measured workload only; rounded HotSpot MiB values supplement periodic samples.")
        compare("gc_heap_gate", gc_gate, raw.get("gc_heap_gate"))
    completed_run = (raw.get("lifecycle") == "completed" and no_failure and clean_clients and normal_exit
                     and measured >= duration and workload.get("connected_clients") == 4
                     and workload_complete
                     and telemetry and gate["passed"] and (not gc_required or gc_gate is not None and gc_gate["passed"]))
    compare("passed", completed_run, raw.get("passed"))
    if expected_plugin is not None:
        if not re.fullmatch(r"[0-9a-f]{64}", expected_plugin):
            raise ValueError("Plugin pin must be a lowercase SHA-256")
        compare("plugin_jar_sha256", expected_plugin, raw.get("plugin_jar_sha256"))
    acceptance = {
        "duration_1800_seconds": duration >= 1800 and measured >= duration,
        "four_clients_complete": clean_clients and workload.get("connected_clients") == 4,
        **workload_checks,
        "heap_limit_512_mib": "-Xmx512M" in raw.get("jvm_arguments", []),
        "normal_exit": normal_exit,
        "no_failure": no_failure,
        "periodic_sample_gate": gate["passed"],
    }
    return {"evidence_consistent": not issues, "issues": issues, "recorded_run_passed": raw.get("passed"),
            "plugin_sha256": raw.get("plugin_jar_sha256"), "kind": raw.get("kind"), "workload_kind": workload_kind,
            "measurement_mode": raw.get("runtime_environment", {}).get("measurement_mode"),
            "statistics": stats, "performance_gate": gate,
            "full_workload_checks": acceptance,
            "full_workload_sample_gate_passed": not issues and all(acceptance.values()),
            "all_observed_heap_at_most_480_mib": all_heap, "gc": gc, "gc_heap_gate": gc_gate,
            "scope": "Independent offline metric/counter recomputation only; personal record journals require a separate audit. "
                     "No server starts, process termination, hardware certification or human acceptance."}


def read_bounded(path, maximum):
    with Path(path).open("rb") as stream:
        data = stream.read(maximum + 1)
    if len(data) > maximum:
        raise ValueError(f"Input exceeds {maximum} bytes")
    return data


def invalid_number(value):
    raise ValueError(f"Invalid JSON number {value}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--result", required=True)
    parser.add_argument("--gc-log", help="Explicit path; does not use absolute paths recorded on the original host")
    parser.add_argument("--expected-plugin-sha256")
    parser.add_argument("--expected-result-sha256")
    parser.add_argument("--output", help="Write a new JSON report; existing files are never overwritten")
    args = parser.parse_args()
    data = read_bounded(args.result, 64 * 1024 * 1024)
    result_hash = hashlib.sha256(data).hexdigest()
    if args.expected_result_sha256 and result_hash != args.expected_result_sha256:
        raise ValueError("Result file does not match the independently provided SHA-256")
    raw = json.loads(data, parse_constant=invalid_number)
    gc_data = read_bounded(args.gc_log, 64 * 1024 * 1024) if args.gc_log else None
    report = audit(raw, gc_data.decode("utf-8").splitlines() if gc_data is not None else None, args.expected_plugin_sha256)
    report["result_sha256"] = result_hash
    report["gc_log_sha256"] = hashlib.sha256(gc_data).hexdigest() if gc_data is not None else None
    output = json.dumps(report, ensure_ascii=False, indent=2, allow_nan=False) + "\n"
    if args.output:
        with Path(args.output).open("x", encoding="utf-8") as destination:
            destination.write(output)
        print(json.dumps({key: report[key] for key in ["evidence_consistent", "recorded_run_passed",
                         "full_workload_sample_gate_passed", "all_observed_heap_at_most_480_mib", "issues"]}))
    else:
        print(output, end="")
    return 0 if report["evidence_consistent"] else 1


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except (OSError, ValueError, KeyError, TypeError, OverflowError) as failure:
        raise SystemExit(f"Benchmark audit failed: {failure}")
