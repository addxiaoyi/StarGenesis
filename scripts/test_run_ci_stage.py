"""Pure mock and temporary-file coverage for fixed CI stage guard boundaries."""
import contextlib
import importlib.util
import io
import json
import os
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

import process_guard
import run_ci_stage as stage


class RunCiStageTest(unittest.TestCase):
    LIMITS = {
        "prepare-helstera": (2, 3600), "prepare-craftengine": (1, 3600),
        "prepare-cookery": (4, 3600), "verify": (2, 3600),
        "settlement-lock": (2, 300), "worker-lock": (2, 300), "radio-lock": (2, 300),
        "release-signer": (1, 1200), "design-signer": (1, 1200),
    }
    INPUTS = (
        "mvnw", "mvnw.cmd", ".mvn/wrapper/maven-wrapper.properties",
        "scripts/prepare_helstera_api.py", "scripts/helstera-api-lock.json",
        "scripts/patches/helstera-owned-visuals.patch", "scripts/patches/HELSTERA-LICENSE.txt",
        "scripts/prepare_craftengine_api.py", "scripts/craftengine-api-lock.json",
        "scripts/prepare_cookery_api.py", "scripts/cookery-api-lock.json", "scripts/cookery-api.init.gradle",
        "stargenesis-api/pom.xml", "stargenesis-design/pom.xml", "stargenesis-sim/pom.xml",
        "stargenesis-integrations/pom.xml", "stargenesis-paper/pom.xml", "stargenesis-helstera/pom.xml",
        "stargenesis-craftengine/pom.xml", "stargenesis-cookery/pom.xml",
        "scripts/test_settlement_process_lock.py", "scripts/SettlementLockProbe.java",
        "scripts/test_worker_directory_lock.py", "scripts/WorkerDirectoryLockProbe.java",
        "scripts/test_radio_journal_process_lock.py", "scripts/test_release_artifact_signer.py",
        "scripts/ReleaseArtifactSigner.java", "scripts/test_signed_design_package_signer.py",
        "scripts/SignedDesignPackageSigner.java", "scripts/probe_results.py", "target/sbom.json",
        "stargenesis-design/src/main/resources/examples/blueprint.json",
        "stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar",
    )

    def fixture(self, directory):
        directory = directory.resolve()
        root = directory / "repository"
        root.mkdir()
        (root / "pom.xml").write_text("<project><version>4.0.0-SNAPSHOT</version></project>", encoding="utf-8")
        for relative in self.INPUTS:
            path = root / relative
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text("fixture", encoding="utf-8")
        home = directory / "jdk"
        (home / "bin").mkdir(parents=True)
        extension = ".exe" if os.name == "nt" else ""
        for name in ("java", "javac"):
            executable = home / "bin" / (name + extension)
            executable.write_bytes(b"fixture, never executed")
            executable.chmod(0o755)
        return root, home, home / "bin" / ("java" + extension)

    def successful_guard(self, command, root, environment, log, **limits):
        log.parent.mkdir(parents=True, exist_ok=True)
        log.write_text("fixture guarded stage\n", encoding="utf-8")
        report = {"passed": True, "status": "passed", "exitCode": 0,
                  "cleanup": {"emptyVerified": True, "activeProcessesBeforeCleanup": 0}}
        Path(str(log) + ".guard.json").write_text(json.dumps(report), encoding="utf-8")
        return report

    def invoke(self, name, root, home, *, guard=None, environment=None):
        environment = {"JAVA_HOME": str(home), "PATH": "fixture-path"} if environment is None else environment
        with patch.object(stage, "__file__", str(root / "scripts/run_ci_stage.py")), \
                patch.object(stage.os, "environ", environment), \
                patch.object(stage, "run_checked", side_effect=guard or self.successful_guard) as guarded:
            result = stage.main([name])
        return result, guarded

    def test_allowlist_and_resource_limits_are_fixed(self):
        self.assertEqual(self.LIMITS, stage.STAGE_LIMITS)
        self.assertNotIn("build-release-candidate", stage.STAGE_LIMITS)

    def test_every_stage_invokes_guard_once_with_fixed_budget_and_own_receipt(self):
        for name, (maximum_java, timeout) in self.LIMITS.items():
            with self.subTest(stage=name), tempfile.TemporaryDirectory() as temporary:
                root, home, java = self.fixture(Path(temporary))
                result, guarded = self.invoke(name, root, home)
                guarded.assert_called_once()
                arguments = guarded.call_args.args
                self.assertEqual(root, arguments[1])
                self.assertEqual(str(home), arguments[2]["JAVA_HOME"])
                self.assertEqual(str(java.parent) + os.pathsep + "fixture-path", arguments[2]["PATH"])
                self.assertEqual(root / f"target/ci-guards/{name}.log", arguments[3])
                self.assertEqual({"max_java_processes": maximum_java, "timeout": timeout}, guarded.call_args.kwargs)
                self.assertEqual(f"target/ci-guards/{name}.log", Path(result["log"]).as_posix())
                self.assertEqual(f"target/ci-guards/{name}.log.guard.json", Path(result["guard"]).as_posix())
                self.assertEqual(64, len(result["logSha256"]))
                self.assertEqual(64, len(result["guardSha256"]))

    def test_prepare_commands_use_current_python_fixed_script_and_work_directory(self):
        for dependency in ("helstera", "craftengine", "cookery"):
            with self.subTest(dependency=dependency), tempfile.TemporaryDirectory() as temporary:
                root, home, java = self.fixture(Path(temporary))
                command = stage.stage_command("prepare-" + dependency, root, home, java)
                expected = [sys.executable, str(root / f"scripts/prepare_{dependency}_api.py"),
                            "--work-dir", str(root / f".work/{dependency}-api")]
                if dependency == "helstera":
                    expected.append("--verify-runtime")
                self.assertEqual(expected, command)

    def test_verify_preserves_profiles_and_goal_with_one_bounded_fork(self):
        with tempfile.TemporaryDirectory() as temporary:
            root, home, java = self.fixture(Path(temporary))
            command = stage.stage_command("verify", root, home, java)
            prefix = [str(root / "mvnw.cmd")] if os.name == "nt" else ["sh", str(root / "mvnw")]
            self.assertEqual(prefix + ["-B", "-ntp", "-T1", "-DforkCount=1",
                "-DargLine=-Xms16m -Xmx256m -XX:MaxMetaspaceSize=128m -XX:+UseSerialGC -XX:ActiveProcessorCount=2",
                "-Phelstera-bridge,craftengine-bridge,cookery-bridge", "verify"], command)
            self.assertNotIn("clean", command)

    def test_lock_commands_wrap_whole_python_scenarios(self):
        probes = {"settlement-lock": ("settlement", "settlement-process-lock"),
                  "worker-lock": ("worker_directory", "worker-directory-lock"),
                  "radio-lock": ("radio_journal", "radio-journal-process-lock")}
        for name, (script_stem, output_stem) in probes.items():
            with self.subTest(stage=name), tempfile.TemporaryDirectory() as temporary:
                root, home, java = self.fixture(Path(temporary))
                script = "test_settlement_process_lock.py" if name == "settlement-lock" else f"test_{script_stem}_lock.py"
                if name == "radio-lock":
                    script = "test_radio_journal_process_lock.py"
                self.assertEqual([sys.executable, str(root / "scripts" / script), "--java-home", str(home),
                    "--plugin-jar", str(root / "stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar"),
                    "--output", str(root / f"target/{output_stem}.json")], stage.stage_command(name, root, home, java))

    def test_release_signer_wraps_whole_python_with_fixed_sbom(self):
        with tempfile.TemporaryDirectory() as temporary:
            root, home, java = self.fixture(Path(temporary))
            self.assertEqual([sys.executable, str(root / "scripts/test_release_artifact_signer.py"),
                "--java", str(java), "--plugin-jar", str(root / "stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar"),
                "--sbom", str(root / "target/sbom.json"), "--output", str(root / "target/release-signer-smoke.json")],
                stage.stage_command("release-signer", root, home, java))

    def test_design_signer_wraps_whole_python_with_fixed_blueprint(self):
        with tempfile.TemporaryDirectory() as temporary:
            root, home, java = self.fixture(Path(temporary))
            self.assertEqual([sys.executable, str(root / "scripts/test_signed_design_package_signer.py"),
                "--java-home", str(home), "--java", str(java), "--plugin-jar",
                str(root / "stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar"),
                "--design", str(root / "stargenesis-design/src/main/resources/examples/blueprint.json"),
                "--output", str(root / "target/signed-design-signer-smoke.json")],
                stage.stage_command("design-signer", root, home, java))

    def test_java_environment_has_bounded_default_without_mutating_parent(self):
        with tempfile.TemporaryDirectory() as temporary:
            root, home, java = self.fixture(Path(temporary))
            environment = {"JAVA_HOME": str(home), "PATH": "fixture"}
            _, guarded = self.invoke("verify", root, home, environment=environment)
            self.assertEqual("-Xms16m -Xmx384m -XX:MaxMetaspaceSize=192m -XX:+UseSerialGC -XX:ActiveProcessorCount=2",
                             guarded.call_args.args[2]["MAVEN_OPTS"])
            self.assertEqual({"JAVA_HOME": str(home), "PATH": "fixture"}, environment)

    def test_explicit_java_and_maven_options_are_preserved(self):
        with tempfile.TemporaryDirectory() as temporary:
            root, home, java = self.fixture(Path(temporary))
            environment = {"JAVA_HOME": str(home), "MAVEN_OPTS": "explicit-maven", "JAVA_TOOL_OPTIONS": "explicit-tools",
                           "JDK_JAVA_OPTIONS": "explicit-jdk", "_JAVA_OPTIONS": "explicit-legacy"}
            _, guarded = self.invoke("verify", root, home, environment=environment)
            for key in ("MAVEN_OPTS", "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS"):
                self.assertEqual(environment[key], guarded.call_args.args[2][key])

    def test_unknown_stage_and_command_passthrough_are_rejected_before_guard(self):
        for arguments in (["unknown"], ["build-release-candidate"], ["verify", "--", "-DskipTests"],
                          ["verify", "--java-home", "elsewhere"], ["verify", "--timeout", "1"]):
            with self.subTest(arguments=arguments), patch.object(stage, "run_checked") as guarded, \
                    contextlib.redirect_stderr(io.StringIO()):
                with self.assertRaises(SystemExit) as failure:
                    stage.main(arguments)
                self.assertEqual(2, failure.exception.code)
                guarded.assert_not_called()
        with patch.object(stage, "run_checked") as guarded, self.assertRaisesRegex(ValueError, "Unknown CI stage"):
            stage.run_stage("unknown")
        guarded.assert_not_called()

    def test_missing_empty_relative_and_malformed_java_home_are_rejected(self):
        for value in (None, "", " ", "relative-jdk", "bad\0jdk", "bad\njdk", "bad\rjdk"):
            with self.subTest(value=value), tempfile.TemporaryDirectory() as temporary:
                root, home, java = self.fixture(Path(temporary))
                environment = {} if value is None else {"JAVA_HOME": value}
                with patch.object(stage, "__file__", str(root / "scripts/run_ci_stage.py")), \
                        patch.object(stage.os, "environ", environment), patch.object(stage, "run_checked") as guarded:
                    with self.assertRaises(ValueError):
                        stage.main(["verify"])
                    guarded.assert_not_called()
                self.assertFalse((root / "target/ci-guards").exists())

    def test_absent_java_home_or_file_in_place_of_directory_is_rejected(self):
        with tempfile.TemporaryDirectory() as temporary:
            root, home, java = self.fixture(Path(temporary))
            for invalid in (Path(temporary) / "absent", root / "pom.xml"):
                with self.subTest(path=invalid), self.assertRaises((OSError, ValueError)):
                    self.invoke("verify", root, home, environment={"JAVA_HOME": str(invalid)})

    def test_missing_java_or_compiler_is_rejected_before_guard(self):
        extension = ".exe" if os.name == "nt" else ""
        for name in ("java", "javac"):
            with self.subTest(tool=name), tempfile.TemporaryDirectory() as temporary:
                root, home, java = self.fixture(Path(temporary))
                (home / "bin" / (name + extension)).unlink()
                with patch.object(stage, "__file__", str(root / "scripts/run_ci_stage.py")), \
                        patch.object(stage.os, "environ", {"JAVA_HOME": str(home)}), \
                        patch.object(stage, "run_checked") as guarded:
                    with self.assertRaisesRegex(ValueError, "JDK tool"):
                        stage.main(["verify"])
                    guarded.assert_not_called()

    def test_required_stage_inputs_are_checked_before_guard(self):
        missing_inputs = {
            "prepare-helstera": "scripts/patches/helstera-owned-visuals.patch",
            "prepare-craftengine": "scripts/craftengine-api-lock.json",
            "prepare-cookery": "scripts/cookery-api.init.gradle", "verify": "stargenesis-cookery/pom.xml",
            "settlement-lock": "scripts/SettlementLockProbe.java", "worker-lock": "scripts/WorkerDirectoryLockProbe.java",
            "radio-lock": "scripts/test_radio_journal_process_lock.py", "release-signer": "target/sbom.json",
            "design-signer": "stargenesis-design/src/main/resources/examples/blueprint.json",
        }
        for name, relative in missing_inputs.items():
            with self.subTest(stage=name), tempfile.TemporaryDirectory() as temporary:
                root, home, java = self.fixture(Path(temporary))
                (root / relative).unlink()
                with patch.object(stage, "__file__", str(root / "scripts/run_ci_stage.py")), \
                        patch.object(stage.os, "environ", {"JAVA_HOME": str(home)}), \
                        patch.object(stage, "run_checked") as guarded:
                    with self.assertRaisesRegex(ValueError, "Required CI stage input"):
                        stage.main([name])
                    guarded.assert_not_called()

    def test_missing_maven_wrapper_configuration_is_rejected(self):
        for name in ("verify", "prepare-helstera", "prepare-craftengine", "prepare-cookery"):
            with self.subTest(stage=name), tempfile.TemporaryDirectory() as temporary:
                root, home, java = self.fixture(Path(temporary))
                (root / ".mvn/wrapper/maven-wrapper.properties").unlink()
                with self.assertRaisesRegex(ValueError, "maven-wrapper.properties"):
                    self.invoke(name, root, home)

    def test_plugin_jar_is_required_for_all_probe_stages(self):
        for name in ("settlement-lock", "worker-lock", "radio-lock", "release-signer", "design-signer"):
            with self.subTest(stage=name), tempfile.TemporaryDirectory() as temporary:
                root, home, java = self.fixture(Path(temporary))
                (root / "stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar").unlink()
                with self.assertRaisesRegex(ValueError, "stargenesis-paper-4.0.0-SNAPSHOT.jar"):
                    self.invoke(name, root, home)

    def test_plugin_version_from_pom_cannot_escape_fixed_input_path(self):
        for version in ("../../elsewhere", "4.0.0/other", "4.0.0\\other", "", "4.0.0 bad"):
            with self.subTest(version=version), tempfile.TemporaryDirectory() as temporary:
                root, home, java = self.fixture(Path(temporary))
                (root / "pom.xml").write_text(f"<project><version>{version}</version></project>", encoding="utf-8")
                with self.assertRaisesRegex(ValueError, "invalid plugin version"):
                    self.invoke("settlement-lock", root, home)

    def test_linked_input_or_ancestor_is_rejected(self):
        for relative in ("scripts", "scripts/prepare_cookery_api.py", ".mvn"):
            with self.subTest(path=relative), tempfile.TemporaryDirectory() as temporary:
                root, home, java = self.fixture(Path(temporary))
                with patch.object(stage, "_linked", side_effect=lambda path: path == root / relative), \
                        self.assertRaisesRegex(ValueError, "linked"):
                    self.invoke("prepare-cookery", root, home)

    def test_existing_logs_and_receipts_are_preserved_and_refused(self):
        for suffix in (".log", ".log.guard.json"):
            with self.subTest(suffix=suffix), tempfile.TemporaryDirectory() as temporary:
                root, home, java = self.fixture(Path(temporary))
                existing = root / ("target/ci-guards/verify" + suffix)
                existing.parent.mkdir()
                existing.write_text("retained failure", encoding="utf-8")
                with self.assertRaisesRegex(ValueError, "already exists"):
                    self.invoke("verify", root, home)
                self.assertEqual("retained failure", existing.read_text(encoding="utf-8"))

    def test_linked_output_parent_and_preparation_directory_are_rejected(self):
        for name, relative in (("verify", "target"), ("verify", "target/ci-guards"),
                               ("prepare-cookery", ".work"), ("prepare-cookery", ".work/cookery-api")):
            with self.subTest(stage=name, path=relative), tempfile.TemporaryDirectory() as temporary:
                root, home, java = self.fixture(Path(temporary))
                with patch.object(stage, "_linked", side_effect=lambda path: path == root / relative), \
                        self.assertRaisesRegex(ValueError, "linked"):
                    self.invoke(name, root, home)

    def test_non_directory_output_parent_is_rejected(self):
        with tempfile.TemporaryDirectory() as temporary:
            root, home, java = self.fixture(Path(temporary))
            (root / "target/ci-guards").write_text("not a directory", encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "parent is not a directory"):
                self.invoke("verify", root, home)

    def test_existing_probe_result_is_not_overwritten(self):
        with tempfile.TemporaryDirectory() as temporary:
            root, home, java = self.fixture(Path(temporary))
            output = root / "target/worker-directory-lock.json"
            output.write_text("retained result", encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "already exists"):
                self.invoke("worker-lock", root, home)
            self.assertEqual("retained result", output.read_text(encoding="utf-8"))

    def test_guard_failure_is_propagated_and_retains_failure_receipt(self):
        with tempfile.TemporaryDirectory() as temporary:
            root, home, java = self.fixture(Path(temporary))
            def fail(command, cwd, environment, log, **limits):
                self.successful_guard(command, cwd, environment, log, **limits)
                receipt = Path(str(log) + ".guard.json")
                receipt.write_text('{"passed": false, "status": "failed"}', encoding="utf-8")
                raise process_guard.GuardError("fixture ownership failure", {"passed": False})
            with self.assertRaisesRegex(process_guard.GuardError, "ownership failure"):
                self.invoke("verify", root, home, guard=fail)
            receipt = root / "target/ci-guards/verify.log.guard.json"
            self.assertIs(False, json.loads(receipt.read_text(encoding="utf-8"))["passed"])
            self.assertFalse((root / "target/ci-guards/summary.json").exists())

    def test_missing_failed_or_unclean_receipt_cannot_report_success(self):
        for mutation in ("missing-log", "missing-receipt", "failed", "nonzero", "unclean", "leftover"):
            with self.subTest(mutation=mutation), tempfile.TemporaryDirectory() as temporary:
                root, home, java = self.fixture(Path(temporary))
                def mutate(command, cwd, environment, log, **limits):
                    report = self.successful_guard(command, cwd, environment, log, **limits)
                    receipt = Path(str(log) + ".guard.json")
                    if mutation == "missing-log":
                        log.unlink()
                    elif mutation == "missing-receipt":
                        receipt.unlink()
                    else:
                        if mutation == "failed": report["passed"] = False
                        elif mutation == "nonzero": report["exitCode"] = 1
                        elif mutation == "unclean": report["cleanup"]["emptyVerified"] = False
                        else: report["cleanup"]["activeProcessesBeforeCleanup"] = 1
                        receipt.write_text(json.dumps(report), encoding="utf-8")
                    return report
                with self.assertRaisesRegex(RuntimeError, "Guarded command evidence"):
                    self.invoke("verify", root, home, guard=mutate)

    def test_import_has_no_stage_or_filesystem_side_effects(self):
        spec = importlib.util.spec_from_file_location("ci_stage_import_fixture", Path(stage.__file__))
        module = importlib.util.module_from_spec(spec)
        with patch.object(process_guard, "run_checked") as guarded, patch.object(Path, "mkdir") as mkdir:
            spec.loader.exec_module(module)
        guarded.assert_not_called()
        mkdir.assert_not_called()


if __name__ == "__main__":
    unittest.main()
