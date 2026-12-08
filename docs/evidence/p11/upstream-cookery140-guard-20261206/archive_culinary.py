"""Archive one exact culinary input inventory without starting Java."""
from contextlib import redirect_stderr, redirect_stdout
from datetime import datetime, timezone
import argparse
import ast
import hashlib
import importlib.util
import io
import json
from pathlib import Path
import re
import runpy
import subprocess
import sys
import unittest
import zipfile


ROOT = Path(__file__).resolve().parents[2]
WORK = Path(__file__).resolve().parent
GUARD_CASES = {
    "prelaunch_denial_never_creates_process": False,
    "accounting_probe_failure_never_verifies_cleanup": False,
    "running_384_mib_line_stops_owned_job": False,
    "remaining_descendant_aborts_batch": False,
    "job_probe_failure_aborts_batch": False,
    "native_normal_exit_and_zero_active_processes": True,
    "native_cmd_wrapper_quotes_space_paths": True,
    "native_orphaned_grandchild_is_owned_and_removed": True,
    "native_kill_on_last_job_handle_close": True,
    "native_assignment_failure_never_runs_suspended_child": True,
    "native_resume_failure_removes_assigned_child": True,
}
UPSTREAMS = {
    "Nicoppara/KaleidoscopeCookery_Plugin": "a93297f271af3a1acfb28384d2db9a27d8214c06",
    "Nodemc-developing/Farmersdelight-Plugin-Pro": "624f5f239fdd9a0d9d5a21d5ec6fc9a7af00c492",
    "Ydxc20091/QLInstruments": "15c2ec6b528528e6bf0e12d58f65dd2e01d57b4b",
    "Ydxc20091/NodeMCTextEffects": "f42096f363963ad0429a442438404fe60b7b33b6",
}


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def read(path):
    return json.loads(path.read_text(encoding="utf-8"))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--prepared", required=True)
    parser.add_argument("--receipt", required=True)
    parser.add_argument("--destination", required=True)
    parser.add_argument("--expected-tests", required=True, type=int)
    parser.add_argument("--expected-classes", required=True, type=int)
    parser.add_argument("--expected-inputs", required=True, type=int)
    args = parser.parse_args()
    for token in (args.prepared, args.receipt, args.destination):
        if not re.fullmatch(r"[a-z0-9][a-z0-9.-]*", token):
            raise RuntimeError("Expected a single safe directory or filename")
    destination = ROOT / "docs/evidence/p11" / args.destination
    if destination.exists():
        raise RuntimeError("Never overwrite an evidence archive")
    spec = importlib.util.spec_from_file_location("culinary_verifier", WORK / "run.py")
    runner = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(runner)
    selection = runner.selection(ROOT)
    inputs = runner.input_hashes(ROOT)
    expected = (args.expected_tests, args.expected_classes, args.expected_inputs)
    if (selection["testCount"], len(selection["classes"]), len(inputs)) != expected:
        raise RuntimeError("Reviewed inventory changed")
    driver_hash = digest(WORK / "run.py")
    test_driver_hash = digest(WORK / "test_run.py")
    prepared = read(WORK / args.prepared / "prepared.json")
    if (read(WORK / args.prepared / "selection.json") != json.loads(json.dumps(dict(selection, sourceHashes=inputs)))
            or prepared["driverSha256"] != driver_hash
            or (prepared["testCount"], prepared["classes"], prepared["sourceFiles"]) != expected
            or prepared["passed"] is not False or prepared["jvmStarted"] is not False
            or prepared["sourceSnapshotCreated"] is not False):
        raise RuntimeError("Prepared metadata is stale or not metadata-only")
    guard = read(WORK / "test_run-result.json")
    cases = guard["cases"]
    if (guard["logicOnly"] is not False
            or guard["javaOrMavenStarted"] is not False
            or guard["runnerUnchanged"] is not True or guard["testDriverUnchanged"] is not True
            or guard["driverSha256"] != driver_hash or guard["testDriverSha256"] != test_driver_hash
            or len(cases) != len(GUARD_CASES) or {case["name"] for case in cases} != set(GUARD_CASES)
            or any(case["nativeChildProcesses"] is not GUARD_CASES[case["name"]] for case in cases)
            or any(case["status"] != "passed" for case in cases if not case["nativeChildProcesses"])
            or any(case["status"] not in ("passed", "not-run-resource-guard") for case in cases if case["nativeChildProcesses"])
            or guard["passed"] is not all(case["status"] == "passed" for case in cases)):
        raise RuntimeError("Current process guard report is stale or inconsistent")
    receipt = read(WORK / args.receipt)
    source_digest = hashlib.sha256(json.dumps(inputs, sort_keys=True, separators=(",", ":")).encode()).hexdigest()
    if (receipt["status"] != "resource-blocked" or receipt["driverSha256"] != driver_hash
            or receipt["sourceManifestSha256"] != source_digest or receipt["jdk"] != prepared["jdk"]
            or receipt["sourceSnapshotCreated"] is not False or receipt["jvmStarted"] is not False
            or not receipt["attemptId"] or (WORK / receipt["label"]).exists()):
        raise RuntimeError("Expected a terminal no-JVM receipt for the exact inputs")
    started = datetime.fromisoformat(receipt["startedAt"])
    ended = datetime.fromisoformat(receipt["endedAt"])
    probes = [json.loads(line) for line in (WORK / "admission.jsonl").read_text(encoding="utf-8").splitlines()]
    probes = [probe for probe in probes if probe.get("attemptId") == receipt["attemptId"]]
    if len(probes) < 3 or (ended - started).total_seconds() < 15:
        raise RuntimeError("Expected a completed bounded admission attempt")
    previous, stable = started, 0
    for index, probe in enumerate(probes):
        timestamp = datetime.fromisoformat(probe["at"])
        if (any(probe[key] != receipt[key] for key in
                ("attemptId", "driverSha256", "sourceManifestSha256", "jdk", "label"))
                or not started <= previous <= timestamp <= ended
                or index > 0 and (timestamp - previous).total_seconds() < 4.5
                or (probe["minimumPhysicalMiB"], probe["minimumCommitMiB"], probe["minimumDiskMiB"],
                    probe["requiredStableSamples"], probe["sampleIntervalSeconds"]) != (1000, 1000, 1024, 3, 5)):
            raise RuntimeError("Admission samples are inconsistent")
        eligible = (not probe.get("probeError") and not probe["otherJavaProcesses"]
                    and probe["physicalMiB"] >= 1000 and probe["commitMiB"] >= 1000 and probe["diskMiB"] >= 1024)
        stable = stable + 1 if eligible else 0
        if probe["stableSamples"] != stable or probe["ready"] is not (stable >= 3) or probe["ready"]:
            raise RuntimeError("Admission readiness is inconsistent")
        previous = timestamp
    checks, log, boundary = {}, io.StringIO(), io.StringIO()
    sys.path.insert(0, str(ROOT / "scripts"))
    suite = unittest.defaultTestLoader.loadTestsFromName("test_prepare_cookery_api")
    with redirect_stdout(log), redirect_stderr(log):
        result = unittest.TextTestRunner(stream=log, verbosity=2).run(suite)
    checks["cookeryPreparation"] = {"passed": result.wasSuccessful(), "tests": result.testsRun,
                                     "failures": len(result.failures), "errors": len(result.errors),
                                     "skipped": len(result.skipped)}
    signer_sources = ["scripts/test_signed_design_package_signer.py", "scripts/test_signer_probe_results.py",
                      "scripts/test_release_artifact_signer.py", "scripts/probe_results.py"]
    signer_hashes = {name: digest(ROOT / name) for name in signer_sources}
    signer_log = io.StringIO()
    suite = unittest.defaultTestLoader.loadTestsFromName("test_signer_probe_results")
    with redirect_stdout(signer_log), redirect_stderr(signer_log):
        result = unittest.TextTestRunner(stream=signer_log, verbosity=2).run(suite)
    signer_unchanged = all(digest(ROOT / name) == expected_hash for name, expected_hash in signer_hashes.items())
    checks["signerProbeResults"] = {"passed": result.wasSuccessful() and signer_unchanged,
                                     "tests": result.testsRun, "failures": len(result.failures),
                                     "errors": len(result.errors), "skipped": len(result.skipped),
                                     "sourceHashes": signer_hashes, "sourcesUnchanged": signer_unchanged,
                                     "scope": "Pure Python mocks; no Java or Maven process launched."}
    mock_suites = (
        ("processGuardMocks", "test_process_guard", "process-guard-mocks.log",
         ["scripts/process_guard.py", "scripts/test_process_guard.py"]),
        ("releaseCandidateBuilder", "test_release_candidate_builder", "release-candidate-builder.log",
         ["scripts/process_guard.py", "scripts/build_release_candidate.py", "scripts/test_release_candidate_builder.py"]),
        ("refreshP11Evidence", "test_refresh_p11_evidence", "refresh-p11-evidence.log",
         ["scripts/process_guard.py", "scripts/build_release_candidate.py", "scripts/refresh_p11_evidence.py",
          "scripts/test_refresh_p11_evidence.py"]),
        ("releaseTestCoverage", "test_release_test_coverage", "release-test-coverage.log",
         ["scripts/process_guard.py", "scripts/build_release_candidate.py", "scripts/test_release_candidate_builder.py",
          "scripts/test_release_test_coverage.py"]),
    )
    mock_logs = {}
    mock_hashes = {source: digest(ROOT / source) for _, _, _, sources in mock_suites for source in sources}
    for name, module, log_name, sources in mock_suites:
        before = {source: digest(ROOT / source) for source in sources}
        suite_log = io.StringIO()
        suite = unittest.defaultTestLoader.loadTestsFromName(module)
        with redirect_stdout(suite_log), redirect_stderr(suite_log):
            result = unittest.TextTestRunner(stream=suite_log, verbosity=2).run(suite)
        after = {source: digest(ROOT / source) for source in sources}
        unchanged = before == after and all(expected_hash == mock_hashes[source] for source, expected_hash in before.items())
        checks[name] = {"passed": result.wasSuccessful() and result.testsRun > 0 and not result.skipped and unchanged,
                        "tests": result.testsRun, "failures": len(result.failures), "errors": len(result.errors),
                        "skipped": len(result.skipped), "sourceHashes": before, "sourceHashesAfter": after,
                        "sourcesUnchanged": unchanged, "log": log_name,
                        "scope": "Pure Python mocks and temporary-file fixtures; no native child, Java or Maven process launched."}
        mock_logs[log_name] = suite_log.getvalue()
    with redirect_stdout(boundary), redirect_stderr(boundary):
        runpy.run_path(str(ROOT / "scripts/check_boundaries.py"), run_name="__main__")
    checks["moduleBoundaries"] = {"passed": True}
    diff = subprocess.run(["git", "diff", "--check"], cwd=ROOT, capture_output=True, text=True, check=False)
    checks["trackedWhitespace"] = {"passed": diff.returncode == 0, "exitCode": diff.returncode}
    changed = subprocess.check_output(["git", "diff", "--name-only", "-z"], cwd=ROOT).decode().split("\0")
    untracked = subprocess.check_output(["git", "ls-files", "--others", "--exclude-standard", "-z"], cwd=ROOT).decode().split("\0")
    paths = sorted({name for name in changed + untracked if name and Path(name).suffix in
                    (".java", ".py", ".md", ".json", ".yml", ".txt") and (ROOT / name).is_file()})
    defects = []
    for name in paths:
        for number, line in enumerate((ROOT / name).read_text(encoding="utf-8-sig").splitlines(), 1):
            if re.match(r"^(?:<{7} |>{7} |={7}$)", line) or line.rstrip(" \t") != line:
                defects.append([name, number])
    checks["changedText"] = {"passed": not defects, "files": len(paths), "defects": defects}
    identities = {}
    java_files = sorted((ROOT / "stargenesis-paper/src/main/java").rglob("*.java"))
    java_files += sorted((ROOT / "stargenesis-paper/src/test/java").rglob("*.java"))
    for path in java_files:
        text = runner.JAVA_TOKEN.sub(lambda match: " " * len(match.group()), path.read_text(encoding="utf-8"))
        package = re.search(r"^\s*package\s+([\w.]+)\s*;", text, re.MULTILINE)
        if not package:
            raise RuntimeError("Java package absent: " + str(path))
        identities.setdefault(package.group(1) + "." + path.stem, []).append(path.relative_to(ROOT).as_posix())
    duplicates = {name: sources for name, sources in identities.items() if len(sources) > 1}
    checks["paperSourceFqcn"] = {"passed": not duplicates, "files": len(java_files), "duplicates": duplicates,
                                 "scope": "Package plus filename only; not a Java compiler."}
    documents = ["README.md", "docs/DEVELOPMENT_PLAN.md", "docs/ENGINEERING_COVERAGE.md",
                 "docs/UPSTREAM_INTEGRATIONS_20261206.md", "docs/COOKERY_UPSTREAM.md", "docs/CULINARY_CATALOG.md",
                 "docs/FARMERSDELIGHT_CATALOG.md", "docs/QLINSTRUMENTS.md", "docs/NODEMC_TEXT_EFFECTS.md",
                 "docs/audits/COOKERY_FARMERSDELIGHT_20261205.md", "docs/audits/COOKERY_140_20261206.md",
                 "docs/PROCESS_GUARD.md", "docs/RELEASE_CANDIDATE_BUILD.md"]
    link_sources = [(name, (ROOT / name).read_text(encoding="utf-8")) for name in documents]
    for name in ("docs/PHASE_STATUS.md", "docs/INTEGRATION_AUDIT.md"):
        patch = subprocess.check_output(["git", "diff", "--unified=0", "--", name], cwd=ROOT).decode()
        link_sources.append((name, "\n".join(line[1:] for line in patch.splitlines()
                                             if line.startswith("+") and not line.startswith("+++"))))
    checked_links, missing = [], []
    for name, text in link_sources:
        for target in re.findall(r"\[[^\]]*\]\(([^)]+)\)", text):
            if re.match(r"[A-Za-z][A-Za-z0-9+.-]*:", target) or target.startswith("#"):
                continue
            linked = ((ROOT / name).parent / target.split("#", 1)[0]).resolve()
            checked_links.append([name, target])
            if not linked.is_file() and linked != destination / "summary.json":
                missing.append([name, target])
    checks["newLocalMarkdownLinks"] = {"passed": not missing, "links": checked_links, "missing": missing,
                                       "pendingSelfReference": str(destination / "summary.json")}
    supplemental_scripts = list(dict.fromkeys(signer_sources + list(mock_hashes)))
    syntax_paths = [WORK / name for name in ("run.py", "test_run.py", "archive_culinary.py")]
    syntax_paths += [ROOT / name for name in supplemental_scripts]
    for path in syntax_paths:
        ast.parse(path.read_text(encoding="utf-8"))
    checks["verificationScriptsSyntax"] = {"passed": True, "files": len(syntax_paths)}
    if not all(check["passed"] for check in checks.values()):
        raise RuntimeError("Lightweight checks failed: " + json.dumps(checks))
    report_names = ["test_run-result.json", "culinary393-test_run-result.json", "test_run-resource-blocked-initial.json",
                    "test_run-native-attempt1-20261206.json", "test_run-native-attempt2-20261206.json",
                    "test_run-native-attempt3-20261206.json", "before-culinary-test_run-result.json",
                    "culinary430-test_run-resource-blocked.json", "before-instrument-test_run-result.json",
                    "before-cookery140-test_run-result.json", "cookery140-driver-native-attempt1.json"]
    reports = {name: {"sha256": digest(WORK / name), "passed": read(WORK / name)["passed"],
                      "driverSha256": read(WORK / name)["driverSha256"],
                      "provesCurrentJavaPass": False} for name in report_names}
    prior_archive_attempts = {"cookery140-archive-attempt1.json": digest(WORK / "cookery140-archive-attempt1.json")}
    destination.mkdir()
    def save(name, value):
        with (destination / name).open("x", encoding="utf-8") as stream:
            json.dump(value, stream, ensure_ascii=False, indent=2)
            stream.write("\n")
    save("selection.json", selection)
    save("source-hashes.json", inputs)
    save("prepared.json", prepared)
    save("static-checks.json", checks)
    save("admission-receipt.json", receipt)
    save("process-guard-reports.json", reports)
    (destination / "admission.jsonl").write_text("".join(json.dumps(probe) + "\n" for probe in probes), encoding="utf-8")
    (destination / "cookery-preparation.log").write_text(log.getvalue(), encoding="utf-8")
    (destination / "signer-probe-results.log").write_text(signer_log.getvalue(), encoding="utf-8")
    for name, content in mock_logs.items():
        (destination / name).write_text(content, encoding="utf-8")
    (destination / "boundaries.log").write_text(boundary.getvalue(), encoding="utf-8")
    (destination / "whitespace.log").write_text(diff.stdout + diff.stderr, encoding="utf-8")
    script_names = ["run.py", "test_run.py", "archive_culinary.py", "culinary393-run.py",
                    "before-culinary-run.py", "before-culinary-test_run.py", "before-cookery140-test_run.py"]
    for name in script_names + report_names + list(prior_archive_attempts):
        (destination / name).write_bytes((WORK / name).read_bytes())
    with zipfile.ZipFile(destination / "source.zip", "x", compression=zipfile.ZIP_STORED) as archive:
        for name, expected_hash in inputs.items():
            data = (ROOT / name).read_bytes()
            if hashlib.sha256(data).hexdigest() != expected_hash:
                raise RuntimeError("Source changed while archiving: " + name)
            archive.writestr(name, data)
    supplemental = documents + ["docs/PHASE_STATUS.md", "docs/INTEGRATION_AUDIT.md",
                                "scripts/check_boundaries.py", "scripts/test_prepare_cookery_api.py"] + supplemental_scripts
    supplemental_hashes = {}
    with zipfile.ZipFile(destination / "supplemental.zip", "x", compression=zipfile.ZIP_STORED) as archive:
        for name in supplemental:
            data = (ROOT / name).read_bytes()
            supplemental_hashes[name] = hashlib.sha256(data).hexdigest()
            archive.writestr(name, data)
    save("supplemental-source-hashes.json", supplemental_hashes)
    if (runner.input_hashes(ROOT) != inputs or digest(WORK / "run.py") != driver_hash
            or digest(WORK / "test_run.py") != test_driver_hash
            or any(digest(ROOT / name) != expected_hash for name, expected_hash in signer_hashes.items())
            or any(digest(ROOT / name) != expected_hash for name, expected_hash in mock_hashes.items())
            or any(digest(ROOT / name) != expected_hash for name, expected_hash in supplemental_hashes.items())
            or any(digest(WORK / name) != report["sha256"] for name, report in reports.items())
            or any(digest(WORK / name) != expected_hash for name, expected_hash in prior_archive_attempts.items())):
        raise RuntimeError("Frozen inputs changed while archiving")
    save("summary.json", {
        "recordedAt": datetime.now(timezone.utc).isoformat(), "localDate": "2026-12-06",
        "baseCommit": subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip(),
        "status": "implementation-unverified-resource-blocked", "passed": False,
        "sourceInputs": len(inputs), "sourceArchiveSha256": digest(destination / "source.zip"),
        "supplementalArchiveSha256": digest(destination / "supplemental.zip"),
        "selectedTests": selection["testCount"], "selectedClasses": len(selection["classes"]),
        "testsByClass": {name: len(value["methods"]) for name, value in selection["classes"].items()},
        "javaCompilationExecuted": False, "javaTestsExecuted": False, "jvmStarted": False,
        "sourceSnapshotCreatedForExecution": False, "sourceZipIsArchivalOnly": True,
        "processGuardVerification": {"passed": guard["passed"],
                                     "purePythonPassed": sum(case["status"] == "passed" and not case["nativeChildProcesses"] for case in cases),
                                     "nativeProcessPassed": sum(case["status"] == "passed" and case["nativeChildProcesses"] for case in cases),
                                     "nativeProcessNotRun": sum(case["status"].startswith("not-run-") for case in cases),
                                     "javaOrMavenStarted": False, "driverSha256": driver_hash,
                                     "testDriverSha256": test_driver_hash,
                                     "reportSha256": reports["test_run-result.json"]["sha256"],
                                     "scope": "Native verification applies only to the archived isolated culinary driver and test driver; it does not authenticate scripts/process_guard.py."},
        "sharedProcessGuardVerification": {"mockCheck": "processGuardMocks", "nativeVerificationExecuted": False,
                                            "isolatedDriverNativeReportAuthenticatesModule": False,
                                            "sourceSha256": mock_hashes["scripts/process_guard.py"],
                                            "scope": "The shared guard and release callers received pure mock checks only; native execution remains unverified."},
        "admission": {"passed": False, "samples": len(probes), "receipt": "admission-receipt.json",
                      "physicalMiB": [probe["physicalMiB"] for probe in probes],
                      "commitMiB": [probe["commitMiB"] for probe in probes],
                      "otherJavaProcesses": [probe["otherJavaProcesses"] for probe in probes]},
        "lightweightChecks": checks, "scriptSha256": {name: digest(destination / name) for name in script_names},
        "priorArchiveAttemptSha256": prior_archive_attempts,
        "upstreamSourceReview": UPSTREAMS, "sourceRevisionsAuthenticateInstalledJars": False,
        "priorReportsProveCurrentJavaPass": False, "fullMatrixRun": False,
        "paperFoliaAcceptance": False, "clientAcceptance": False, "stageGatesPassed": False,
        "commitCreated": False, "push": False, "goalComplete": False,
        "limits": ["Selected simple Java test methods were inventoried only, not compiled or executed.",
                   "The source ZIP is an evidence archive, not the runner's post-admission execution snapshot.",
                   "All historical native failures and passes remain; unexecuted current-driver cases are not passes.",
                   "The isolated driver's native result does not authenticate the shared guard module or release callers.",
                   "No other task processes, prior failure evidence or JVM dumps were removed."]})
    manifest = {path.name: digest(path) for path in destination.iterdir() if path.is_file()}
    save("manifest.json", manifest)
    print(json.dumps({"archived": str(destination), "testsInventoried": selection["testCount"],
                      "javaExecuted": False, "checksPassed": True, "sourceArchiveSha256": digest(destination / "source.zip")}))


if __name__ == "__main__":
    main()
