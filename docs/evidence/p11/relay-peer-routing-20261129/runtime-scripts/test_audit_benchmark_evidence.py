import unittest
from copy import deepcopy
from datetime import datetime, timedelta, timezone

from audit_benchmark_evidence import audit, gc_observations


def constant(value, count):
    return dict(count=count, min=value, mean=value, p50=value, p95=value, max=value)


def fixture():
    empty = dict(count=0, min=None, mean=None, p50=None, p95=None, max=None)
    samples = [dict(elapsed_seconds=i * 15, tps=20, tick_duration_p95_ms=2,
                    available_memory_bytes=2048 * 2**20, rss_bytes=900 * 2**20,
                    heap_used_bytes=400 * 2**20) for i in range(1, 121)]
    statistics = {"tps": constant(20, 120), "tick_duration_mean_ms": empty.copy(),
                  "tick_duration_median_ms": empty.copy(), "tick_duration_p95_ms": constant(2, 120),
                  "tick_duration_max_ms": empty.copy(), "cpu_percent_of_one_core": empty.copy(),
                  "available_memory_mib": constant(2048, 120), "rss_mib": constant(900, 120),
                  "private_mib": empty.copy(), "heap_used_mib": constant(400, 120)}
    return {"lifecycle": "completed", "kind": "paper", "passed": True,
            "plugin_jar_sha256": "a" * 64, "requested_duration_seconds": 1800,
            "measured_duration_seconds": 1800, "sample_interval_seconds": 15,
            "memory_sample_interval_seconds": 60, "samples": samples,
            "benchmark_started_at": "2026-11-25T00:00:00.000Z",
            "performance": statistics, "telemetry_complete": True,
            "performance_gate": {"passed": True, "limits": {
                "minimumTpsP50": 19, "maximumTickDurationP95Milliseconds": 50,
                "minimumAvailableMemoryMebibytes": 1024, "maximumRssMebibytes": 1536,
                "maximumHeapUsedMebibytes": 480, "minimumMetricSampleCoverage": 0.8,
                "minimumHeapSampleCoverage": 0.8}, "checks": {
                    "metric_sample_coverage": {"passed": True, "actual": {
                        "tps": 120, "tickDuration": 120, "availableMemory": 120, "rss": 120}, "minimum": 96},
                    "heap_sample_coverage": {"passed": True, "actual": 120, "minimum": 24},
                    "median_tps": {"passed": True, "actual": 20, "minimum": 19},
                    "tick_duration_p95_ms": {"passed": True, "actual": 2, "maximum": 50, "source": "server p95"},
                    "available_memory_mib": {"passed": True, "actual_minimum": 2048, "minimum": 1024},
                    "rss_mib": {"passed": True, "actual_maximum": 900, "maximum": 1536},
                    "heap_used_mib": {"passed": True, "actual_maximum": 400, "maximum": 480}}},
            "client_diagnostics": {f"client{i}": {"events": [{"event": "end", "reason": "benchmark complete"}]}
                                   for i in range(4)},
            "workload": {"connected_clients": 4, "simulated_ticks": 72000, "advance_commands": 720, "status_commands": 3600},
            "jvm_arguments": ["-Xmx512M"], "cleanup_errors": [], "server_exit": {"code": 0, "signal": None},
            "runtime_environment": {"measurement_mode": "shared-host"}}


class AuditTest(unittest.TestCase):
    def version_three(self, milliseconds=1800600, peak_milliseconds=1800800):
        raw, lines = self.version_two(434)
        begin = datetime(2026, 11, 25, tzinfo=timezone.utc)
        date = lambda ms: (begin + timedelta(milliseconds=ms)).isoformat(timespec="milliseconds").replace("+00:00", "Z")
        raw.update(benchmark_format_version=3, measured_duration_milliseconds=milliseconds,
                   measured_duration_seconds=milliseconds / 1000,
                   benchmark_finished_at=date(milliseconds), cleanup_started_at=date(milliseconds + 1))
        lines.append(f"[{date(peak_milliseconds)}][1800s][info][gc] GC(2) Pause Young (Normal) 490M->120M(512M) 1.000ms")
        if peak_milliseconds <= milliseconds:
            raw["passed"] = False
            raw["gc_heap_gate"].update(passed=False, collection_summaries=2, maximum_before_mib_rounded=490)
        return raw, lines

    def test_format_three_uses_fractional_workload_end_and_keeps_legacy_semantics(self):
        for ms, peak, passed in [(1800400, 1800200, False), (1800600, 1800800, True),
                                 (1800600, 1800600, False), (1800600, 1800601, True)]:
            with self.subTest(milliseconds=ms, peak=peak):
                raw, lines = self.version_three(ms, peak)
                report = audit(raw, lines)
                self.assertTrue(report["evidence_consistent"], report["issues"])
                self.assertEqual(report["recorded_run_passed"], passed)
                self.assertEqual(report["gc"]["collection_summaries"], 1 if passed else 2)
        raw, lines = self.version_two(490)
        self.assertTrue(audit(raw, lines)["evidence_consistent"])
        self.assertTrue(audit(fixture())["evidence_consistent"])

    def test_format_three_rejects_rounded_mismatched_or_downgraded_windows(self):
        mutations = [lambda r: r.update(measured_duration_seconds=1801),
                     lambda r: r.update(measured_duration_seconds=1800.6000000001),
                     lambda r: r.update(measured_duration_milliseconds=1800601),
                     lambda r: r.update(benchmark_finished_at="2026-11-25T00:30:01.000Z"),
                     lambda r: r.update(cleanup_started_at="2026-11-25T00:30:00.599Z"),
                     lambda r: r.update(benchmark_started_at="2026-11-25T00:30:01.000Z"),
                     lambda r: r.update(benchmark_format_version=2),
                     lambda r: r.update(benchmark_format_version=1),
                     lambda r: r["samples"][-1].update(elapsed_seconds=1800.601)]
        for change in mutations:
            raw, lines = self.version_three(); change(raw)
            self.assertFalse(audit(raw, lines)["evidence_consistent"])

    def test_format_three_requires_integer_milliseconds_and_canonical_endpoints(self):
        raw, lines = self.version_three()
        for bad in [None, True, -1, 1800600.0, "1800600", float("nan"), 2**53]:
            copy = deepcopy(raw); copy["measured_duration_milliseconds"] = bad
            with self.assertRaises(ValueError): audit(copy, lines)
        for field in ["benchmark_started_at", "benchmark_finished_at", "cleanup_started_at"]:
            for bad in [None, False, 1, "bad", "2026-11-25T00:30:00Z", "2026-11-25T00:30:00.600",
                        "2026-11-25T00:30:00.600001Z", "2026-11-25T00:30:00.600+00:00"]:
                copy = deepcopy(raw); copy[field] = bad
                with self.assertRaises(ValueError): audit(copy, lines)
        copy = deepcopy(raw); del copy["benchmark_finished_at"]
        with self.assertRaises(ValueError): audit(copy, lines)

    def test_format_three_without_gc_logging_still_validates_exact_window(self):
        raw, _ = self.version_three()
        raw.update(gc_log=None, gc_heap_gate=None); raw["jvm_arguments"].pop()
        self.assertTrue(audit(raw)["evidence_consistent"])
        raw["cleanup_started_at"] = "2026-11-25T00:30:00.599Z"
        self.assertFalse(audit(raw)["evidence_consistent"])

    def version_two(self, before):
        raw = fixture()
        raw.update(benchmark_format_version=2, gc_log="recorded/benchmark-gc.log", passed=before <= 480,
                   gc_heap_gate=dict(passed=before <= 480, maximum_heap_mib=480, collection_summaries=1,
                                     full_collections=0, maximum_before_mib_rounded=before,
                                     scope="Measured workload only; rounded HotSpot MiB values supplement periodic samples."))
        raw["jvm_arguments"].append("-Xlog:gc*:file=benchmark-gc.log:time,uptime,level,tags:filecount=0")
        lines = [f"[2026-11-25T00:15:00.000+0000][900s][info][gc] GC(1) Pause Young (Normal) {before}M->120M(512M) 3.123ms"]
        return raw, lines

    def test_format_two_final_outcome_includes_gc_peak_even_when_periodic_samples_pass(self):
        for peak in [434, 480, 481, 490]:
            with self.subTest(peak=peak):
                raw, lines = self.version_two(peak)
                report = audit(raw, lines)
                self.assertTrue(report["evidence_consistent"], report["issues"])
                self.assertTrue(report["full_workload_sample_gate_passed"])
                self.assertEqual(report["recorded_run_passed"], peak <= 480)
                self.assertEqual(report["all_observed_heap_at_most_480_mib"], peak <= 480)

    def test_format_two_cannot_hide_required_gc_evidence_or_forge_its_gate(self):
        raw, lines = self.version_two(481)
        self.assertFalse(audit(raw)["evidence_consistent"])
        for mutate in [lambda r: r.update(passed=True), lambda r: r.pop("gc_heap_gate"),
                       lambda r: r.pop("benchmark_format_version"), lambda r: r.update(gc_log=None),
                       lambda r: r.update(gc_log=""), lambda r: r["jvm_arguments"].pop(),
                       lambda r: r["gc_heap_gate"].update(maximum_heap_mib=600),
                       lambda r: r["gc_heap_gate"].update(maximum_before_mib_rounded=434),
                       lambda r: r["gc_heap_gate"].update(collection_summaries=2)]:
            raw, lines = self.version_two(481); mutate(raw)
            self.assertFalse(audit(raw, lines)["evidence_consistent"])

    def test_format_two_without_gc_logging_explicitly_retains_periodic_scope(self):
        raw = fixture(); raw.update(benchmark_format_version=2, gc_log=None, gc_heap_gate=None)
        report = audit(raw)
        self.assertTrue(report["evidence_consistent"], report["issues"])
        self.assertTrue(report["recorded_run_passed"])
        self.assertIsNone(report["all_observed_heap_at_most_480_mib"])
        for version in [True, 0, 4, "2"]:
            raw["benchmark_format_version"] = version
            with self.assertRaises(ValueError): audit(raw)

    def test_malformed_and_impossible_measured_gc_summaries_are_not_silently_ignored(self):
        raw, lines = self.version_two(434)
        for bad in [lines[0].replace("434M->", "badM->"), lines[0].replace("434M->", "513M->"),
                    lines[0].replace("120M", "513M"), lines[0].replace("GC(1)", "GC(9007199254740992)"),
                    lines[0].replace("3.123ms", "NaNms")]:
            with self.assertRaises(ValueError): audit(raw, lines + [bad])

    def test_personal_load_is_separate_and_requires_all_six_domains(self):
        raw = fixture()
        raw["workload"] = dict(kind="personal-storage", connected_clients=4, rounds=360, transactions=1440,
                               prepared_records=24, domains={domain: 240 for domain in
                               ["program", "blueprint", "laboratory", "ecology", "arena", "protocol-chips"]})
        report = audit(raw)
        self.assertTrue(report["evidence_consistent"], report["issues"])
        self.assertTrue(report["full_workload_sample_gate_passed"])
        self.assertNotIn("factory_72000_ticks", report["full_workload_checks"])
        raw["workload"]["domains"]["laboratory"] -= 1
        self.assertFalse(audit(raw)["evidence_consistent"])
        raw["workload"]["domains"]["laboratory"] += 1
        raw["workload"]["transactions"] -= 1
        self.assertFalse(audit(raw)["evidence_consistent"])
        raw["workload"]["kind"] = "unknown"
        with self.assertRaises(ValueError):
            audit(raw)

    def test_sample_pass_is_distinct_from_gc_peak_and_isolation(self):
        raw = fixture()
        report = audit(raw, ["[2026-11-25T00:15:00.000+0000][900s][info][gc] GC(1) Pause Young (Normal) 485M->120M(512M) 3.123ms"])
        self.assertTrue(report["evidence_consistent"])
        self.assertTrue(report["full_workload_sample_gate_passed"])
        self.assertFalse(report["all_observed_heap_at_most_480_mib"])
        self.assertEqual(report["measurement_mode"], "shared-host")
        self.assertEqual(report["gc"]["maximum_before_mib_rounded"], 485)

    def test_recorded_memory_failure_is_consistent_without_becoming_a_pass(self):
        raw = fixture()
        for sample in raw["samples"]:
            sample["heap_used_bytes"] = 481 * 2**20
        raw["performance"]["heap_used_mib"] = constant(481, 120)
        raw["performance_gate"]["checks"]["heap_used_mib"].update(passed=False, actual_maximum=481)
        raw["performance_gate"]["passed"] = False
        raw["passed"] = False
        report = audit(raw)
        self.assertTrue(report["evidence_consistent"], report["issues"])
        self.assertFalse(report["recorded_run_passed"])
        self.assertFalse(report["full_workload_sample_gate_passed"])

    def test_detects_relaxed_limit_forged_summary_or_missing_samples(self):
        for mutation in [
            lambda r: r["performance_gate"]["limits"].update(maximumHeapUsedMebibytes=600),
            lambda r: r["performance"]["heap_used_mib"].update(max=399),
            lambda r: r["samples"].pop(),
            lambda r: r.update(lifecycle="running"),
            lambda r: r.update(telemetry_complete=1),
            lambda r: r["samples"][1].update(elapsed_seconds=15),
            lambda r: r["samples"][0].update(tps=True),
            lambda r: r["client_diagnostics"]["client0"].update(events=[{"event": "error", "message": "disconnected"}]),
            lambda r: r["server_exit"].update(code=137, signal="SIGKILL"),
        ]:
            raw = fixture(); mutation(raw)
            self.assertFalse(audit(raw)["evidence_consistent"])

    def test_artifact_pin_does_not_accept_another_build(self):
        self.assertTrue(audit(fixture(), expected_plugin="a" * 64)["evidence_consistent"])
        self.assertFalse(audit(fixture(), expected_plugin="b" * 64)["evidence_consistent"])
        with self.assertRaises(ValueError):
            audit(fixture(), expected_plugin="untrusted")

    def test_full_workload_requires_duration_commands_and_heap_cap(self):
        raw = fixture()
        raw["jvm_arguments"] = ["-Xmx1G"]
        raw["workload"]["simulated_ticks"] = 100
        report = audit(raw)
        self.assertTrue(report["evidence_consistent"])
        self.assertFalse(report["full_workload_sample_gate_passed"])
        self.assertFalse(report["full_workload_checks"]["heap_limit_512_mib"])

    def test_gc_filter_excludes_startup_and_shutdown_and_rejects_duplicates(self):
        line = lambda at, count: f"[{at}][900s][info][gc] GC({count}) Pause Full (G1 Compaction Pause) 490M->100M(512M) 5.000ms"
        events = [line("2026-11-24T23:59:59.999+0000", 1), line("2026-11-25T00:05:00.000+0000", 2),
                  line("2026-11-25T00:30:00.001+0000", 3)]
        review = gc_observations(events, fixture()["benchmark_started_at"], 1800)
        self.assertEqual(review["collection_summaries"], 1)
        self.assertEqual(review["full_collections"], 1)
        self.assertEqual(review["events"][0]["elapsed_seconds"], 300)
        with self.assertRaises(ValueError):
            gc_observations(events + [events[1]], fixture()["benchmark_started_at"], 1800)
        self.assertFalse(audit(fixture(), ["unparseable"])["evidence_consistent"])

    def test_invalid_intervals_and_nonfinite_duration_are_rejected(self):
        for field, value in [("sample_interval_seconds", 0), ("memory_sample_interval_seconds", True),
                             ("requested_duration_seconds", -1), ("measured_duration_seconds", float("nan"))]:
            raw = fixture(); raw[field] = value
            with self.assertRaises(ValueError):
                audit(raw)

    def test_missing_server_exit_and_invalid_sample_shapes_cannot_pass(self):
        raw = fixture(); raw["server_exit"] = None; raw["passed"] = False
        report = audit(raw)
        self.assertTrue(report["evidence_consistent"])
        self.assertFalse(report["full_workload_sample_gate_passed"])
        raw["samples"] = [None]
        with self.assertRaises(ValueError):
            audit(raw)
        with self.assertRaises(ValueError):
            audit([])


if __name__ == "__main__":
    unittest.main()
