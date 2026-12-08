from contextlib import ExitStack, nullcontext
import ctypes
import json
import os
from pathlib import Path
import signal
import subprocess
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import MagicMock, Mock, patch

import process_guard as guard


READY = {"physicalMiB": 4000, "availableMemoryBudgetMiB": 6000, "diskMiB": 9000}


class FakeClock:
    def __init__(self):
        self.value = 0
        self.sleeps = []

    def monotonic(self):
        return self.value

    def sleep(self, seconds):
        self.sleeps.append(seconds)
        self.value += seconds


class FakeOwnedProcess:
    ownership = "mock-owned-process-group"

    def __init__(self, *, running=False, exit_code=0, residual=()):
        self.pid = None
        self.process = None
        self.running = running
        self.exit_code = exit_code
        self.residual = set(residual)
        self.started = False
        self.terminated = False
        self.closed = False

    def start(self, command, cwd, environment, log):
        self.pid = 177
        self.process = object()
        self.started = True
        log.write(b"mock command output\n")

    def poll(self):
        return None if self.running else self.exit_code

    def wait(self, timeout):
        self.running = False
        return self.exit_code

    def owned_pids(self):
        return self.residual | ({177} if self.running else set())

    def active_processes(self):
        return len(self.owned_pids())

    def terminate(self):
        self.terminated = True
        self.running = False
        self.residual.clear()

    def release_root(self):
        self.process = None

    def close(self):
        self.closed = True
        self.release_root()


class GuardTestCase(unittest.TestCase):
    def setUp(self):
        self.stack = ExitStack()
        self.addCleanup(self.stack.close)
        for name in ("Popen", "run", "call", "check_call", "check_output"):
            self.stack.enter_context(patch.object(subprocess, name, side_effect=AssertionError("Real subprocess forbidden")))
        self.clock = FakeClock()
        self.stack.enter_context(patch.object(guard.time, "monotonic", self.clock.monotonic))
        self.stack.enter_context(patch.object(guard.time, "sleep", self.clock.sleep))
        self.directory = Path(self.stack.enter_context(tempfile.TemporaryDirectory()))
        self.log_path = self.directory / "run.log"

    @staticmethod
    def sequence(values):
        iterator = iter(values)
        last = values[-1]

        def next_value(*arguments):
            nonlocal last
            last = next(iterator, last)
            if isinstance(last, BaseException):
                raise last
            return dict(last)

        return next_value

    def runner(self, process=None, resources=None, tables=None, **arguments):
        self.process = process if process is not None else FakeOwnedProcess()
        self.stack.enter_context(patch.object(guard, "_serial_lock", nullcontext))
        self.stack.enter_context(patch.object(guard, "_platform", return_value="linux"))
        self.new_process = self.stack.enter_context(patch.object(guard, "_new_process", return_value=self.process))
        self.stack.enter_context(patch.object(guard, "_resource_snapshot", side_effect=self.sequence(resources or [READY])))
        self.stack.enter_context(patch.object(guard, "_process_table", side_effect=self.sequence(tables or [{}])))
        options = {"command": ["mock-java", "--safe"], "cwd": self.directory, "env": None,
                   "log_path": self.log_path}
        options.update(arguments)
        return guard.run_checked(**options)

    def refused(self, reason, **arguments):
        with self.assertRaises(guard.GuardError) as caught:
            self.runner(**arguments)
        report = caught.exception.report
        self.assertFalse(report["passed"])
        self.assertEqual(reason, report["reason"])
        self.assertEqual(report, json.loads(Path(str(self.log_path) + ".guard.json").read_text(encoding="utf-8")))
        return report


class RunCheckedTests(GuardTestCase):
    def test_success_requires_three_spaced_samples_and_verified_empty_cleanup(self):
        report = self.runner()
        self.assertTrue(report["passed"])
        self.assertEqual([5, 5], self.clock.sleeps)
        self.assertEqual([1, 2, 3], [sample["stableSamples"] for sample in report["admission"]["samples"]])
        self.assertEqual(0, report["exitCode"])
        self.assertTrue(report["cleanup"]["emptyVerified"])
        self.assertEqual(0, report["cleanup"]["activeProcessesBeforeCleanup"])
        self.assertFalse(self.process.terminated)
        self.assertTrue(self.process.closed)
        self.assertEqual({"executableName": "mock-java", "argumentCount": 1}, report["command"])
        self.assertEqual(report, json.loads(Path(str(self.log_path) + ".guard.json").read_text(encoding="utf-8")))

    def test_low_memory_admission_is_bounded_and_does_not_create_backend(self):
        report = self.refused("admission-resource-blocked", resources=[dict(READY, physicalMiB=1399)])
        self.assertEqual(15, self.clock.value)
        self.assertEqual(4, len(report["admission"]["samples"]))
        self.new_process.assert_not_called()

    def test_low_commit_budget_admission_does_not_create_backend(self):
        self.refused("admission-resource-blocked", resources=[dict(READY, availableMemoryBudgetMiB=1399)])
        self.new_process.assert_not_called()

    def test_low_disk_admission_does_not_create_backend(self):
        self.refused("admission-resource-blocked", resources=[dict(READY, diskMiB=2047)])
        self.new_process.assert_not_called()

    def test_resource_probe_failure_never_starts_a_process(self):
        report = self.refused("admission-probe-unavailable", resources=[OSError("unknown")])
        self.assertIn("probeError", report["admission"]["samples"][0])
        self.new_process.assert_not_called()

    def test_process_probe_failure_never_starts_a_process(self):
        self.refused("admission-probe-unavailable", tables=[PermissionError("unknown")])
        self.new_process.assert_not_called()

    def test_existing_java_blocks_admission_without_termination(self):
        self.refused("admission-resource-blocked", tables=[{29: {"name": "java.exe"}}])
        self.new_process.assert_not_called()
        self.assertFalse(self.process.terminated)

    def test_admission_requires_consecutive_eligible_samples(self):
        samples = [READY, dict(READY, diskMiB=1), READY, READY]
        self.refused("admission-resource-blocked", resources=samples)
        self.new_process.assert_not_called()

    def test_prelaunch_rechecks_resources(self):
        self.refused("prelaunch-admission-changed", resources=[READY, READY, READY, dict(READY, physicalMiB=1)])
        self.new_process.assert_not_called()

    def test_prelaunch_rechecks_java_inventory(self):
        self.refused("prelaunch-admission-changed", tables=[{}, {}, {}, {31: {"name": "java"}}])
        self.new_process.assert_not_called()

    def test_invalid_java_budgets_are_rejected(self):
        for budget in (0, 9, True, 1.0, "1"):
            with self.subTest(budget=budget):
                self.refused("invalid-java-budget", max_java_processes=budget)
                self.new_process.assert_not_called()

    def test_invalid_timeouts_are_rejected(self):
        for timeout in (0, -1, True, float("nan"), float("inf"), "3"):
            with self.subTest(timeout=timeout):
                self.refused("invalid-timeout", timeout=timeout)
                self.new_process.assert_not_called()

    def test_invalid_commands_are_rejected(self):
        for command in ([], (), "java", [""], ["java", "a\0b"]):
            with self.subTest(command=command):
                self.refused("invalid-command", command=command)
                self.new_process.assert_not_called()

    def test_invalid_environment_is_rejected(self):
        for environment in ({"x": 1}, {"a=b": "x"}, {"": "x"}, {"x": "a\0b"}, []):
            with self.subTest(environment=environment):
                self.refused("invalid-environment", env=environment)
                self.new_process.assert_not_called()

    def test_runtime_memory_failure_terminates_only_owned_backend(self):
        process = FakeOwnedProcess(running=True)
        report = self.refused("runtime-memory", process=process,
                              resources=[READY] * 4 + [dict(READY, physicalMiB=383)])
        self.assertTrue(process.terminated)
        self.assertTrue(report["cleanup"]["emptyVerified"])

    def test_runtime_available_budget_failure_terminates_owned_backend(self):
        process = FakeOwnedProcess(running=True)
        self.refused("runtime-memory", process=process,
                     resources=[READY] * 4 + [dict(READY, availableMemoryBudgetMiB=383)])
        self.assertTrue(process.terminated)

    def test_runtime_disk_failure_terminates_owned_backend(self):
        process = FakeOwnedProcess(running=True)
        self.refused("runtime-disk", process=process, resources=[READY] * 4 + [dict(READY, diskMiB=255)])
        self.assertTrue(process.terminated)

    def test_runtime_probe_failure_still_cleans_owned_backend(self):
        process = FakeOwnedProcess(running=True)
        self.refused("guard-probe-or-operation-failed", process=process, resources=[READY] * 4 + [OSError("unknown")])
        self.assertTrue(process.terminated)

    def test_runtime_timeout_terminates_owned_backend(self):
        process = FakeOwnedProcess(running=True)
        self.refused("runtime-timeout", process=process, timeout=1)
        self.assertTrue(process.terminated)
        self.assertEqual([5, 5, 0.5, 0.5], self.clock.sleeps)

    def test_new_unowned_java_is_reported_and_only_owned_backend_is_stopped(self):
        process = FakeOwnedProcess(running=True)
        report = self.refused("runtime-other-java", process=process,
                              tables=[{}] * 4 + [{177: {"name": "java"}, 29: {"name": "javaw.exe"}}])
        self.assertEqual([29], report["runtime"]["otherJavaProcesses"])
        self.assertTrue(process.terminated)

    def test_owned_java_budget_is_enforced(self):
        process = FakeOwnedProcess(running=True, residual={178})
        report = self.refused("runtime-java-budget", process=process,
                              tables=[{}] * 4 + [{177: {"name": "java"}, 178: {"name": "java"}}])
        self.assertEqual(2, report["runtime"]["peakOwnedJavaProcesses"])
        self.assertTrue(process.terminated)

    def test_explicit_two_java_budget_allows_two_owned_java_processes(self):
        process = FakeOwnedProcess(running=True, residual={178})
        process.poll = Mock(side_effect=[None, 0, 0])

        def owned():
            if process.poll.call_count >= 2:
                process.running = False
                process.residual.clear()
                return set()
            return {177, 178}

        process.owned_pids = owned
        report = self.runner(process=process, max_java_processes=2,
                             tables=[{}] * 4 + [{177: {"name": "java"}, 178: {"name": "java"}}, {}])
        self.assertTrue(report["passed"])
        self.assertEqual(2, report["runtime"]["peakOwnedJavaProcesses"])

    def test_nonzero_exit_is_not_success(self):
        report = self.refused("nonzero-exit", process=FakeOwnedProcess(exit_code=7))
        self.assertEqual(7, report["exitCode"])
        self.assertTrue(report["cleanup"]["emptyVerified"])

    def test_leftover_descendants_are_cleaned_but_run_still_fails(self):
        process = FakeOwnedProcess(residual={178})
        report = self.refused("owned-descendants-remained", process=process)
        self.assertTrue(process.terminated)
        self.assertEqual(1, report["cleanup"]["activeProcessesBeforeCleanup"])
        self.assertTrue(report["cleanup"]["emptyVerified"])

    def test_backend_start_failure_still_cleans_the_owned_scope(self):
        process = FakeOwnedProcess()

        def failed_start(*arguments):
            process.pid, process.process, process.running = 177, object(), True
            raise OSError("start failed after native creation")

        process.start = failed_start
        report = self.refused("guard-probe-or-operation-failed", process=process)
        self.assertFalse(report["process"]["started"])
        self.assertEqual(177, report["process"]["pid"])
        self.assertTrue(process.terminated)
        self.assertTrue(report["cleanup"]["emptyVerified"])

    def test_serial_lock_refusal_is_preserved_without_starting(self):
        self.stack.enter_context(patch.object(guard, "_serial_lock", side_effect=guard._Refused("serial-lock-unavailable")))
        with self.assertRaises(guard.GuardError) as caught:
            guard.run_checked(["mock"], self.directory, None, self.log_path)
        self.assertEqual("serial-lock-unavailable", caught.exception.report["reason"])

    def test_receipt_write_failure_is_never_success(self):
        self.stack.enter_context(patch.object(guard, "_persist", side_effect=OSError("read only")))
        with self.assertRaises(guard.GuardError) as caught:
            self.runner()
        self.assertEqual("guard-report-write-failed", caught.exception.report["reason"])
        self.assertFalse(self.process.started)


class CleanupTests(GuardTestCase):
    def test_initial_accounting_failure_is_sticky_after_later_zero(self):
        process = FakeOwnedProcess()
        process.active_processes = Mock(side_effect=[OSError("unknown"), 0])
        result = guard._stop_owned(process)
        self.assertFalse(result["emptyVerified"])
        self.assertTrue(result["terminationRequested"])
        self.assertEqual(0, result["activeProcesses"])
        self.assertIn("initial-accounting", result["errors"][0])

    def test_final_accounting_failure_cannot_verify_empty_scope(self):
        process = FakeOwnedProcess()
        process.active_processes = Mock(side_effect=[0, OSError("unknown")])
        result = guard._stop_owned(process)
        self.assertFalse(result["emptyVerified"])
        self.assertTrue(process.closed)

    def test_termination_failure_is_recorded_and_never_success(self):
        process = FakeOwnedProcess(running=True)
        process.terminate = Mock(side_effect=OSError("denied"))
        result = guard._stop_owned(process)
        self.assertFalse(result["emptyVerified"])
        self.assertIn("terminate-owned", result["errors"][0])
        self.assertTrue(process.closed)

    def test_wait_failure_is_recorded_and_close_still_runs(self):
        process = FakeOwnedProcess(running=True)
        process.process = object()
        process.wait = Mock(side_effect=subprocess.TimeoutExpired("mock", 30))
        result = guard._stop_owned(process)
        self.assertFalse(result["emptyVerified"])
        self.assertTrue(any("root-wait" in value for value in result["errors"]))
        self.assertTrue(process.closed)

    def test_close_failure_cannot_be_reported_as_verified_cleanup(self):
        process = FakeOwnedProcess()
        process.close = Mock(side_effect=OSError("close failed"))
        result = guard._stop_owned(process)
        self.assertFalse(result["emptyVerified"])
        self.assertFalse(result["closed"])

    def test_nonempty_scope_cleanup_has_a_fixed_deadline(self):
        process = FakeOwnedProcess(residual={178})
        process.terminate = Mock()
        result = guard._stop_owned(process)
        self.assertFalse(result["emptyVerified"])
        self.assertGreaterEqual(self.clock.value, 30)
        self.assertLess(self.clock.value, 31)
        self.assertTrue(process.closed)


class LinuxAccountingTests(GuardTestCase):
    def memory_files(self, *, membership="/team/job", root="/", mount="/sys/fs/cgroup"):
        files = {
            "/proc/self/cgroup": "0::" + membership + "\n",
            "/proc/self/mountinfo": "31 22 0:28 " + root + " " + mount + " rw - cgroup2 cgroup rw\n",
            "/proc/meminfo": "MemTotal: 8192000 kB\nMemAvailable: 4096000 kB\nSwapTotal: 2048000 kB\nSwapFree: 1024000 kB\n",
        }
        relative = Path(membership.removeprefix(root).lstrip("/"))
        current = Path(mount) / relative
        while True:
            for name, value in (("memory.max", "max"), ("memory.current", "0"),
                                ("memory.swap.max", "max"), ("memory.swap.current", "0")):
                files[str(current / name).replace("\\", "/")] = value
            if str(current).replace("\\", "/") == mount:
                break
            current = current.parent
        return files

    def read_files(self, files):
        def read(path):
            key = str(path).replace("\\", "/")
            if key not in files:
                raise FileNotFoundError(key)
            value = files[key]
            if isinstance(value, BaseException):
                raise value
            return value

        return self.stack.enter_context(patch.object(guard, "_read_text", side_effect=read))

    def test_linux_available_budget_is_memory_plus_remaining_swap(self):
        self.read_files(self.memory_files())
        result = guard._linux_memory()
        self.assertEqual(4000, result["physicalMiB"])
        self.assertEqual(5000, result["availableMemoryBudgetMiB"])
        self.assertNotIn("commitMiB", result)
        self.assertEqual(3, result["cgroupAncestors"])

    def test_linux_memory_and_swap_are_bounded_by_every_visible_ancestor(self):
        files = self.memory_files()
        files["/sys/fs/cgroup/team/memory.max"] = str(1800 * guard._MIB)
        files["/sys/fs/cgroup/team/memory.current"] = str(500 * guard._MIB)
        files["/sys/fs/cgroup/team/job/memory.swap.max"] = str(400 * guard._MIB)
        files["/sys/fs/cgroup/team/job/memory.swap.current"] = str(150 * guard._MIB)
        self.read_files(files)
        result = guard._linux_memory()
        self.assertEqual(1300, result["physicalMiB"])
        self.assertEqual(1550, result["availableMemoryBudgetMiB"])

    def test_true_hierarchy_root_without_nonroot_memory_interfaces_is_supported(self):
        files = self.memory_files()
        for name in ("memory.max", "memory.current", "memory.swap.max", "memory.swap.current"):
            files.pop("/sys/fs/cgroup/" + name)
        files["/sys/fs/cgroup/cgroup.controllers"] = "cpuset cpu io memory pids\n"
        self.read_files(files)
        self.assertEqual(5000, guard._linux_memory()["availableMemoryBudgetMiB"])

    def test_partial_missing_root_memory_interfaces_are_rejected(self):
        files = self.memory_files()
        files.pop("/sys/fs/cgroup/memory.max")
        files["/sys/fs/cgroup/cgroup.controllers"] = "memory"
        self.read_files(files)
        with self.assertRaises(OSError):
            guard._linux_memory()

    def test_missing_root_interfaces_without_memory_controller_are_rejected(self):
        files = self.memory_files()
        for name in ("memory.max", "memory.current", "memory.swap.max", "memory.swap.current"):
            files.pop("/sys/fs/cgroup/" + name)
        files["/sys/fs/cgroup/cgroup.controllers"] = "cpu pids"
        self.read_files(files)
        with self.assertRaises(OSError):
            guard._linux_memory()

    def test_delegated_mount_root_limits_are_counted(self):
        files = self.memory_files(membership="/team/job", root="/team", mount="/guard")
        files["/guard/memory.max"] = str(1600 * guard._MIB)
        files["/guard/memory.current"] = str(700 * guard._MIB)
        self.read_files(files)
        result = guard._linux_memory()
        self.assertEqual(900, result["physicalMiB"])
        self.assertEqual(2, result["cgroupAncestors"])

    def test_missing_delegated_root_interfaces_are_rejected(self):
        files = self.memory_files(membership="/team/job", root="/team", mount="/guard")
        for name in ("memory.max", "memory.current", "memory.swap.max", "memory.swap.current"):
            files.pop("/guard/" + name)
        files["/guard/cgroup.controllers"] = "memory"
        self.read_files(files)
        with self.assertRaises(OSError):
            guard._linux_memory()

    def test_unknown_or_negative_cgroup_usage_is_rejected(self):
        for value in ("-1", "unknown", "1 2"):
            with self.subTest(value=value):
                files = self.memory_files()
                files["/sys/fs/cgroup/team/job/memory.current"] = value
                with patch.object(guard, "_read_text", side_effect=lambda path: files[str(path).replace("\\", "/")]):
                    with self.assertRaises(OSError):
                        guard._linux_memory()

    def test_cgroup_migration_during_probe_is_rejected(self):
        files = self.memory_files()
        membership_reads = 0

        def read(path):
            nonlocal membership_reads
            key = str(path).replace("\\", "/")
            if key == "/proc/self/cgroup":
                membership_reads += 1
                return files[key] if membership_reads == 1 else "0::/different\n"
            return files[key]

        self.stack.enter_context(patch.object(guard, "_read_text", side_effect=read))
        with self.assertRaisesRegex(OSError, "context changed"):
            guard._linux_memory()

    def test_cgroup_mount_mapping_uses_hierarchy_root_and_decodes_escapes(self):
        mount, directory, root_visible = guard._cgroup_directory(
            "0::/team/job\n", "31 22 0:28 /team /guard\\040space rw - cgroup2 cgroup rw\n")
        self.assertEqual(Path("/guard space"), mount)
        self.assertEqual(Path("/guard space/job"), directory)
        self.assertFalse(root_visible)

    def test_cgroup_mount_mapping_prefers_the_shallowest_visible_ancestor(self):
        mount, directory, root_visible = guard._cgroup_directory(
            "0::/team/job\n",
            "32 22 0:28 /team /delegated rw - cgroup2 cgroup rw\n"
            "31 22 0:28 / /sys/fs/cgroup rw - cgroup2 cgroup rw\n")
        self.assertEqual(Path("/sys/fs/cgroup"), mount)
        self.assertEqual(Path("/sys/fs/cgroup/team/job"), directory)
        self.assertTrue(root_visible)

    def test_multiple_visible_mounts_do_not_hide_a_shallower_ancestor_limit(self):
        files = self.memory_files()
        files["/proc/self/mountinfo"] += "32 22 0:28 /team /delegated rw - cgroup2 cgroup rw\n"
        files["/sys/fs/cgroup/memory.max"] = str(1000 * guard._MIB)
        files["/sys/fs/cgroup/memory.current"] = str(100 * guard._MIB)
        self.read_files(files)
        self.assertEqual(900, guard._linux_memory()["physicalMiB"])

    def test_missing_or_duplicate_cgroup_v2_membership_is_rejected(self):
        for membership in ("1:memory:/x\n", "0::/x\n0::/y\n", "0::/../x\n"):
            with self.subTest(membership=membership):
                with self.assertRaises(OSError):
                    guard._cgroup_directory(membership, "31 22 0:28 / /guard rw - cgroup2 cgroup rw\n")

    def test_proc_stat_parsing_retains_group_session_and_start_identity(self):
        fields = ["S", "3", "77", "77"] + ["0"] * 15 + ["987"]
        result = guard._parse_proc_stat("77 (java (worker)) " + " ".join(fields) + "\n", 77)
        self.assertEqual("java (worker)", result["name"])
        self.assertEqual((3, 77, 77, 987), tuple(result[key] for key in ("parent", "group", "session", "startTime")))

    def test_proc_stat_invalid_identity_and_incomplete_inventory_are_rejected(self):
        for value in ("88 (java) S 1 2 3", "77 (java) S 1 2 3", "invalid"):
            with self.subTest(value=value):
                with self.assertRaises(OSError):
                    guard._parse_proc_stat(value, 77)


class PosixOwnershipTests(GuardTestCase):
    def process(self, table):
        self.stack.enter_context(patch.object(guard.os, "getpgrp", return_value=10, create=True))
        self.stack.enter_context(patch.object(guard.signal, "SIGKILL", 9, create=True))
        self.stack.enter_context(patch.object(guard, "_linux_process_table", return_value=table))
        process = guard._PosixGroupProcess()
        process.pid, process.start_time = 177, 123
        return process

    @staticmethod
    def entry(group=177, session=177, start=123):
        return {"group": group, "session": session, "startTime": start}

    def test_popen_creates_a_new_session_and_closes_unrelated_descriptors(self):
        child = Mock(pid=177)
        popen = self.stack.enter_context(patch.object(guard.subprocess, "Popen", return_value=child))
        self.stack.enter_context(patch.object(guard, "_platform", return_value="linux"))
        process = self.process({177: self.entry()})
        with self.log_path.open("wb") as log:
            process.start(["mock"], self.directory, {"A": "B"}, log)
            options = popen.call_args.kwargs
            self.assertTrue(options["start_new_session"])
            self.assertTrue(options["close_fds"])
            self.assertIs(options["stdout"], log)
            self.assertEqual(subprocess.DEVNULL, options["stdin"])
            self.assertEqual(subprocess.STDOUT, options["stderr"])
        self.assertEqual(123, process.start_time)

    def test_owned_inventory_excludes_other_groups(self):
        process = self.process({177: self.entry(), 178: self.entry(), 29: self.entry(group=29, session=29)})
        self.assertEqual({177, 178}, process.owned_pids())

    def test_terminate_signals_only_the_verified_owned_group(self):
        process = self.process({177: self.entry(), 29: self.entry(group=29, session=29)})
        killpg = self.stack.enter_context(patch.object(guard.os, "killpg", create=True))
        kill = self.stack.enter_context(patch.object(guard.os, "kill"))
        process.terminate()
        killpg.assert_called_once_with(177, signal.SIGKILL)
        kill.assert_not_called()

    def test_reused_root_pid_cannot_be_signalled(self):
        process = self.process({177: self.entry(start=124)})
        killpg = self.stack.enter_context(patch.object(guard.os, "killpg", create=True))
        with self.assertRaisesRegex(OSError, "reused"):
            process.terminate()
        killpg.assert_not_called()

    def test_changed_session_cannot_be_signalled(self):
        process = self.process({177: self.entry(), 178: self.entry(session=29)})
        killpg = self.stack.enter_context(patch.object(guard.os, "killpg", create=True))
        with self.assertRaisesRegex(OSError, "session changed"):
            process.terminate()
        killpg.assert_not_called()

    def test_parent_or_system_process_group_cannot_be_signalled(self):
        process = self.process({})
        killpg = self.stack.enter_context(patch.object(guard.os, "killpg", create=True))
        for identity in (0, 1, 10):
            with self.subTest(identity=identity):
                process.pid = identity
                with self.assertRaises(OSError):
                    process.terminate()
        killpg.assert_not_called()

    def test_unverified_root_identity_with_group_members_is_never_signalled(self):
        for table in ({177: self.entry()}, {178: self.entry()}):
            with self.subTest(table=table):
                process = self.process(table)
                process.start_time = None
                killpg = self.stack.enter_context(patch.object(guard.os, "killpg", create=True))
                with self.assertRaisesRegex(OSError, "start identity"):
                    process.owned_pids()
                with self.assertRaisesRegex(OSError, "start identity"):
                    process.terminate()
                killpg.assert_not_called()

    def test_unverified_root_identity_with_empty_group_can_verify_zero_without_signalling(self):
        process = self.process({29: self.entry(group=29, session=29)})
        process.start_time = None
        killpg = self.stack.enter_context(patch.object(guard.os, "killpg", create=True))
        self.assertEqual(set(), process.owned_pids())
        self.assertEqual(0, process.active_processes())
        process.terminate()
        killpg.assert_not_called()


class WindowsOwnershipTests(GuardTestCase):
    def backend(self, *, assign=True, resume=1):
        self.events = []
        native = SimpleNamespace(GetCurrentProcess=Mock(return_value=1), DUPLICATE_SAME_ACCESS=2,
                                 WAIT_TIMEOUT=258, WAIT_OBJECT_0=0,
                                 DuplicateHandle=Mock(side_effect=[21, 22]),
                                 CloseHandle=Mock(), TerminateProcess=Mock(),
                                 WaitForSingleObject=Mock(return_value=0), GetExitCodeProcess=Mock(return_value=0))

        def create(*arguments):
            self.events.append("create-suspended")
            return 31, 32, 177, 178

        native.CreateProcess = Mock(side_effect=create)

        def limits(job, information, pointer, size):
            self.assertEqual(0x2000, pointer._obj.basic.flags)
            self.events.append("kill-on-close")
            return True

        def assignment(*arguments):
            self.events.append("assign")
            return assign

        def resumption(*arguments):
            self.events.append("resume")
            return resume

        def query(job, information, pointer, size, returned):
            if information == 1:
                pointer._obj.activeProcesses = 0
            else:
                pointer._obj.assigned = pointer._obj.listed = 0
            return True

        kernel = SimpleNamespace(CreateJobObjectW=Mock(return_value=11),
                                 SetInformationJobObject=Mock(side_effect=limits),
                                 AssignProcessToJobObject=Mock(side_effect=assignment),
                                 ResumeThread=Mock(side_effect=resumption),
                                 QueryInformationJobObject=Mock(side_effect=query),
                                 TerminateJobObject=Mock(return_value=True))
        self.stack.enter_context(patch.object(guard, "_windows_support", return_value=(native, kernel, lambda descriptor: descriptor)))
        self.stack.enter_context(patch.object(guard.subprocess, "STARTUPINFO", lambda: SimpleNamespace(), create=True))
        self.stack.enter_context(patch.object(guard.ctypes, "WinError", lambda code: OSError("mock native error"), create=True))
        self.stack.enter_context(patch.object(guard.ctypes, "get_last_error", return_value=5, create=True))
        return guard._WindowsJobProcess(), native, kernel

    def start(self, process, command=None):
        with self.log_path.open("wb") as log:
            process.start(command or ["java.exe", "-version"], self.directory, None, log)

    def test_windows_root_is_assigned_to_kill_on_close_job_before_resume(self):
        process, native, kernel = self.backend()
        self.start(process)
        self.assertEqual(["kill-on-close", "create-suspended", "assign", "resume"], self.events)
        self.assertEqual(0x00000004 | 0x08000000, native.CreateProcess.call_args.args[5])
        startup = native.CreateProcess.call_args.args[8]
        self.assertEqual({"handle_list": [21, 22]}, startup.lpAttributeList)
        self.assertEqual((21, 22, 22), (startup.hStdInput, startup.hStdOutput, startup.hStdError))
        self.assertTrue(process.assigned)
        self.assertTrue(process.resumed)
        self.assertTrue(process.kill_on_close)
        self.assertEqual([32, 21, 22], [call.args[0] for call in native.CloseHandle.call_args_list])
        kernel.TerminateJobObject.assert_not_called()

    def test_assign_failure_never_resumes_and_only_terminates_unassigned_root(self):
        process, native, kernel = self.backend(assign=False)
        with self.assertRaises(OSError):
            self.start(process)
        kernel.ResumeThread.assert_not_called()
        process.terminate()
        native.TerminateProcess.assert_called_once_with(31, 1)
        kernel.TerminateJobObject.assert_not_called()

    def test_resume_failure_retains_job_ownership_for_cleanup(self):
        process, native, kernel = self.backend(resume=0)
        with self.assertRaisesRegex(OSError, "exactly once"):
            self.start(process)
        self.assertTrue(process.assigned)
        self.assertFalse(process.resumed)
        process.terminate()
        kernel.TerminateJobObject.assert_called_once_with(11, 1)
        native.TerminateProcess.assert_not_called()

    def test_windows_batch_command_uses_explicit_system_command_interpreter(self):
        process, native, kernel = self.backend()
        self.stack.enter_context(patch.object(guard.os, "environ", dict(os.environ, SystemRoot="C:/Windows")))
        self.start(process, ["C:/Build Tools/mvn.cmd", "verify"])
        arguments = native.CreateProcess.call_args.args
        self.assertEqual(Path("C:/Windows") / "System32/cmd.exe", Path(arguments[0]))
        self.assertIn(' /d /s /c "', arguments[1])
        self.assertIn('"C:/Build Tools/mvn.cmd" verify', arguments[1])

    def test_windows_scope_termination_uses_only_its_job(self):
        process, native, kernel = self.backend()
        self.start(process)
        process.terminate()
        kernel.TerminateJobObject.assert_called_once_with(11, 1)
        native.TerminateProcess.assert_not_called()

    def test_windows_batch_metacharacters_are_rejected_before_native_creation(self):
        for value in ("&", "|", "<", ">", "^", "(", ")", "%", "!", "\r", "\n"):
            with self.subTest(value=value):
                process, native, kernel = self.backend()
                with self.assertRaisesRegex(OSError, "metacharacters"):
                    self.start(process, ["mvnw.cmd", "before" + value + "after"])
                native.CreateProcess.assert_not_called()
                kernel.ResumeThread.assert_not_called()

    def test_windows_batch_path_metacharacters_are_rejected(self):
        process, native, kernel = self.backend()
        with self.assertRaisesRegex(OSError, "metacharacters"):
            self.start(process, ["C:/Build&Check/mvnw.cmd", "verify"])
        native.CreateProcess.assert_not_called()

    def test_windows_close_releases_job_then_root_handle(self):
        process, native, kernel = self.backend()
        self.start(process)
        native.CloseHandle.reset_mock()
        process.close()
        self.assertEqual([11, 31], [call.args[0] for call in native.CloseHandle.call_args_list])
        self.assertIsNone(process.job)
        self.assertIsNone(process.process)


class SerialLockTests(GuardTestCase):
    def test_busy_thread_lock_is_refused_without_filesystem_lock(self):
        lock = Mock()
        lock.acquire.return_value = False
        self.stack.enter_context(patch.object(guard, "_THREAD_LOCK", lock))
        opened = self.stack.enter_context(patch.object(guard.os, "open"))
        with self.assertRaises(guard._Refused) as caught:
            with guard._serial_lock():
                self.fail("The busy serial lock was admitted")
        self.assertEqual("serial-lock-unavailable", caught.exception.reason)
        opened.assert_not_called()
        lock.release.assert_not_called()

    def test_descriptor_is_closed_if_fdopen_fails(self):
        lock = Mock()
        lock.acquire.return_value = True
        self.stack.enter_context(patch.object(guard, "_THREAD_LOCK", lock))
        self.stack.enter_context(patch.object(guard, "_platform", return_value="linux"))
        self.stack.enter_context(patch.object(guard.os, "open", return_value=73))
        self.stack.enter_context(patch.object(guard.os, "fdopen", side_effect=OSError("open failed")))
        closed = self.stack.enter_context(patch.object(guard.os, "close"))
        with self.assertRaises(OSError):
            with guard._serial_lock():
                self.fail("fdopen failure was ignored")
        closed.assert_called_once_with(73)
        lock.release.assert_called_once_with()


if __name__ == "__main__":
    unittest.main()
