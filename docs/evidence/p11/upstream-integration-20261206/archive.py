"""Archive frozen current inputs and lightweight checks without starting a JVM."""
from contextlib import redirect_stderr, redirect_stdout
from datetime import datetime, timezone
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
DESTINATION = ROOT / "docs/evidence/p11/upstream-integration-20261206"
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


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def save(name, value):
    with (DESTINATION / name).open("x", encoding="utf-8") as stream:
        json.dump(value, stream, ensure_ascii=False, indent=2)
        stream.write("\n")


def main():
    sys.path.insert(0, str(ROOT / "scripts"))
    spec = importlib.util.spec_from_file_location("upstream_verifier", WORK / "run.py")
    runner = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(runner)
    selection = runner.selection(ROOT)
    inputs = runner.input_hashes(ROOT)
    if selection["testCount"] != 291 or len(selection["classes"]) != 14 or len(inputs) != 473:
        raise RuntimeError("Frozen current inventory changed; review before archiving")
    prepared = json.loads((WORK / "frozen-final-21/prepared.json").read_text(encoding="utf-8"))
    prepared_selection = json.loads((WORK / "frozen-final-21/selection.json").read_text(encoding="utf-8"))
    driver_hash = digest(WORK / "run.py")
    if (prepared_selection != json.loads(json.dumps(dict(selection, sourceHashes=inputs)))
            or prepared["driverSha256"] != driver_hash):
        raise RuntimeError("Final prepared inventory or driver is stale")
    if DESTINATION.exists():
        raise RuntimeError("Never overwrite an evidence archive")
    guard_report_data = (WORK / "test_run-result.json").read_bytes()
    guard_report = json.loads(guard_report_data)
    guard_cases = guard_report["cases"]
    if (guard_report["driverSha256"] != driver_hash
            or guard_report["testDriverSha256"] != digest(WORK / "test_run.py")
            or guard_report["runnerUnchanged"] is not True or guard_report["testDriverUnchanged"] is not True
            or guard_report["javaOrMavenStarted"] is not False
            or len(guard_cases) != len(GUARD_CASES)
            or {case["name"] for case in guard_cases} != set(GUARD_CASES)
            or any(case["nativeChildProcesses"] is not GUARD_CASES[case["name"]] for case in guard_cases)
            or any(case["status"] != "passed" for case in guard_cases if not case["nativeChildProcesses"])
            or any(case["status"] not in ("passed", "not-run-resource-guard", "not-run-logic-only")
                   for case in guard_cases if case["nativeChildProcesses"])
            or guard_report["passed"] is not all(case["status"] == "passed" for case in guard_cases)):
        raise RuntimeError("Process guard report is stale, incomplete, or inconsistent")
    guard_verification = {
        "passed": guard_report["passed"],
        "purePythonPassed": sum(case["status"] == "passed" and not case["nativeChildProcesses"] for case in guard_cases),
        "nativeProcessPassed": sum(case["status"] == "passed" and case["nativeChildProcesses"] for case in guard_cases),
        "nativeProcessNotRun": sum(case["status"].startswith("not-run-") for case in guard_cases),
        "driverSha256": driver_hash, "testDriverSha256": guard_report["testDriverSha256"],
        "reportSha256": hashlib.sha256(guard_report_data).hexdigest(),
        "scope": "Pure-Python substitutes do not prove native Windows job ownership or cleanup."}
    initial_guard_path = WORK / "test_run-resource-blocked-initial.json"
    initial_guard_data = initial_guard_path.read_bytes()
    initial_guard_hash = hashlib.sha256(initial_guard_data).hexdigest()
    initial_guard = json.loads(initial_guard_data)
    if (initial_guard["passed"] is not False or initial_guard["javaOrMavenStarted"] is not False
            or len(initial_guard["cases"]) != 11
            or sum(case["status"] == "passed" and not case["nativeChildProcesses"] for case in initial_guard["cases"]) != 5
            or sum(case["status"] == "not-run-resource-guard" and case["nativeChildProcesses"]
                   for case in initial_guard["cases"]) != 6):
        raise RuntimeError("Initial native resource-blocked process report is inconsistent")
    guard_verification["priorNativeResourceBlock"] = {
        "reportSha256": initial_guard_hash,
        "minimumObservedPhysicalMiB": initial_guard["minimumObservedPhysicalMiB"],
        "minimumObservedCommitMiB": initial_guard["minimumObservedCommitMiB"],
        "provesCurrentDriverPass": False}
    checks = {}
    log = io.StringIO()
    suite = unittest.defaultTestLoader.loadTestsFromName("test_prepare_cookery_api")
    with redirect_stdout(log), redirect_stderr(log):
        result = unittest.TextTestRunner(stream=log, verbosity=2).run(suite)
    checks["cookeryPreparation"] = {"tests": result.testsRun, "failures": len(result.failures),
                                    "errors": len(result.errors), "skipped": len(result.skipped),
                                    "passed": result.wasSuccessful()}
    if not result.wasSuccessful():
        raise RuntimeError(log.getvalue())
    boundary = io.StringIO()
    with redirect_stdout(boundary), redirect_stderr(boundary):
        runpy.run_path(str(ROOT / "scripts/check_boundaries.py"), run_name="__main__")
    checks["moduleBoundaries"] = {"passed": True}
    diff = subprocess.run(["git", "diff", "--check"], cwd=ROOT, capture_output=True, text=True, check=False)
    checks["trackedWhitespace"] = {"passed": diff.returncode == 0, "exitCode": diff.returncode}
    changed = subprocess.check_output(["git", "diff", "--name-only", "-z"], cwd=ROOT).decode("utf-8").split("\0")
    untracked = subprocess.check_output(["git", "ls-files", "--others", "--exclude-standard", "-z"], cwd=ROOT).decode("utf-8").split("\0")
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
            raise RuntimeError("Java package is absent: " + str(path))
        identities.setdefault(package.group(1) + "." + path.stem, []).append(path.relative_to(ROOT).as_posix())
    duplicates = {name: sources for name, sources in identities.items() if len(sources) > 1}
    checks["paperSourceFqcn"] = {"passed": not duplicates, "files": len(java_files), "duplicates": duplicates,
                                 "scope": "package plus filename; nested types not counted"}
    documents = ["docs/UPSTREAM_INTEGRATIONS_20261206.md", "docs/COOKERY_UPSTREAM.md",
                 "docs/FARMERSDELIGHT_CATALOG.md", "docs/QLINSTRUMENTS.md", "docs/NODEMC_TEXT_EFFECTS.md",
                 "docs/audits/COOKERY_FARMERSDELIGHT_20261205.md"]
    link_sources = [(name, (ROOT / name).read_text(encoding="utf-8")) for name in documents]
    for name in ("docs/PHASE_STATUS.md", "docs/INTEGRATION_AUDIT.md"):
        patch = subprocess.check_output(["git", "diff", "--unified=0", "--", name], cwd=ROOT).decode("utf-8")
        link_sources.append((name, "\n".join(line[1:] for line in patch.splitlines()
                                             if line.startswith("+") and not line.startswith("+++"))))
    checked_links, missing = [], []
    for name, text in link_sources:
        for target in re.findall(r"\[[^\]]*\]\(([^)]+)\)", text):
            if re.match(r"[A-Za-z][A-Za-z0-9+.-]*:", target) or target.startswith("#"):
                continue
            destination = ((ROOT / name).parent / target.split("#", 1)[0]).resolve()
            checked_links.append([name, target])
            if not destination.is_file():
                missing.append([name, target])
    checks["newLocalMarkdownLinks"] = {"passed": not missing, "links": checked_links, "missing": missing}
    for name in ("run.py", "archive.py", "test_run.py"):
        ast.parse((WORK / name).read_text(encoding="utf-8"))
    checks["verificationScriptsSyntax"] = {"passed": True, "files": 3}
    if not all(value["passed"] for value in checks.values()):
        raise RuntimeError("Lightweight checks failed: " + json.dumps(checks))
    receipt = json.loads((WORK / "admission-final-21-admission.json").read_text(encoding="utf-8"))
    source_digest = hashlib.sha256(json.dumps(inputs, sort_keys=True, separators=(",", ":")).encode("utf-8")).hexdigest()
    if (receipt["status"] != "resource-blocked" or receipt["driverSha256"] != driver_hash
            or receipt["sourceManifestSha256"] != source_digest
            or receipt["label"] != "admission-final-21" or receipt["jdk"] != "21"
            or receipt["sourceSnapshotCreated"] is not False or receipt["jvmStarted"] is not False
            or not receipt["attemptId"] or not receipt["endedAt"]):
        raise RuntimeError("Expected a terminal resource-blocked receipt for the exact current inputs")
    started = datetime.fromisoformat(receipt["startedAt"])
    ended = datetime.fromisoformat(receipt["endedAt"])
    probes = [json.loads(line) for line in (WORK / "admission.jsonl").read_text(encoding="utf-8").splitlines()
              if json.loads(line)["label"] == receipt["label"]]
    if len(probes) < 3 or (ended - started).total_seconds() < 15:
        raise RuntimeError("Expected a completed bounded admission attempt")
    stable, previous = 0, started
    for index, probe in enumerate(probes):
        timestamp = datetime.fromisoformat(probe["at"])
        if (any(probe[key] != receipt[key] for key in
                ("attemptId", "driverSha256", "sourceManifestSha256", "jdk"))
                or not started <= previous <= timestamp <= ended
                or (index > 0 and (timestamp - previous).total_seconds() < 4.5)
                or probe["minimumPhysicalMiB"] != 1000 or probe["minimumCommitMiB"] != 1000
                or probe["minimumDiskMiB"] != 1024 or probe["requiredStableSamples"] != 3
                or probe["sampleIntervalSeconds"] != 5):
            raise RuntimeError("Admission samples are not bound to the completed current attempt")
        eligible = (not probe.get("probeError") and not probe["otherJavaProcesses"]
                    and probe["physicalMiB"] >= 1000 and probe["commitMiB"] >= 1000 and probe["diskMiB"] >= 1024)
        stable = stable + 1 if eligible else 0
        if probe["stableSamples"] != stable or probe["ready"] is not (stable >= 3) or probe["ready"]:
            raise RuntimeError("Admission readiness is inconsistent with raw samples")
        previous = timestamp
    if (WORK / "admission-final-21").exists():
        raise RuntimeError("A final run output exists; inspect before recording no execution")
    DESTINATION.mkdir()
    save("selection.json", selection)
    save("source-hashes.json", inputs)
    save("prepared.json", prepared)
    save("static-checks.json", checks)
    save("process-guard-verification.json", guard_verification)
    save("admission-receipt.json", receipt)
    (DESTINATION / "cookery-preparation.log").write_text(log.getvalue(), encoding="utf-8")
    (DESTINATION / "boundaries.log").write_text(boundary.getvalue(), encoding="utf-8")
    (DESTINATION / "whitespace.log").write_text(diff.stdout + diff.stderr, encoding="utf-8")
    (DESTINATION / "admission.jsonl").write_text("".join(json.dumps(probe) + "\n" for probe in probes), encoding="utf-8")
    scripts = {}
    for name in ("run.py", "archive.py", "test_run.py", "test_run-result.json"):
        source = WORK / name
        data = source.read_bytes()
        scripts[name] = hashlib.sha256(data).hexdigest()
        if name == "run.py" and scripts[name] != driver_hash:
            raise RuntimeError("Frozen driver changed while archiving")
        if name == "test_run.py" and scripts[name] != guard_report["testDriverSha256"]:
            raise RuntimeError("Verified process guard test changed while archiving")
        if name == "test_run-result.json" and scripts[name] != guard_verification["reportSha256"]:
            raise RuntimeError("Process guard report changed while archiving")
        (DESTINATION / name).write_bytes(data)
    initial_guard_data = initial_guard_path.read_bytes()
    if hashlib.sha256(initial_guard_data).hexdigest() != initial_guard_hash:
        raise RuntimeError("Initial native resource-blocked report changed while archiving")
    (DESTINATION / initial_guard_path.name).write_bytes(initial_guard_data)
    with zipfile.ZipFile(DESTINATION / "source.zip", "x", compression=zipfile.ZIP_STORED) as archive:
        for name, expected in inputs.items():
            data = (ROOT / name).read_bytes()
            if hashlib.sha256(data).hexdigest() != expected:
                raise RuntimeError("Source changed while archiving: " + name)
            archive.writestr(name, data)
    if runner.input_hashes(ROOT) != inputs or digest(WORK / "run.py") != driver_hash:
        raise RuntimeError("Source or frozen driver changed after archiving")
    save("supplemental-source-hashes.json", {name: digest(ROOT / name) for name in
         ("scripts/check_boundaries.py", "scripts/test_prepare_cookery_api.py")})
    save("summary.json", {
        "recordedAt": datetime.now(timezone.utc).isoformat(), "localDate": "2026-12-06",
        "baseCommit": subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip(),
        "status": "implementation-unverified-resource-blocked", "passed": False,
        "sourceInputs": len(inputs), "sourceArchiveSha256": digest(DESTINATION / "source.zip"),
        "selectedTests": selection["testCount"], "selectedClasses": len(selection["classes"]),
        "bridgeTests": {"cookery": 33, "farmersdelight": 40, "instrument": 26, "textfx": 25},
        "sharedTests": 121, "existingOptionalLifecycleTests": 46,
        "javaCompilationExecuted": False, "javaTestsExecuted": False, "jvmStarted": False,
        "admission": {"passed": False, "samples": len(probes),
                      "physicalMiB": [probe["physicalMiB"] for probe in probes],
                      "commitMiB": [probe["commitMiB"] for probe in probes],
                      "otherJavaProcesses": [probe["otherJavaProcesses"] for probe in probes]},
        "lightweightChecks": checks, "processGuardVerification": guard_verification, "scriptSha256": scripts,
        "upstreamSourceReview": {
            "Nicoppara/KaleidoscopeCookery_Plugin": "17673fae390df445ba315fb0bb46fe50b2be5535",
            "Nodemc-developing/Farmersdelight-Plugin-Pro": "624f5f239fdd9a0d9d5a21d5ec6fc9a7af00c492",
            "Ydxc20091/QLInstruments": "15c2ec6b528528e6bf0e12d58f65dd2e01d57b4b",
            "Ydxc20091/NodeMCTextEffects": "f42096f363963ad0429a442438404fe60b7b33b6"},
        "sourceRevisionsAuthenticateInstalledJars": False,
        "priorReportsProveCurrentJavaPass": False, "fullMatrixRun": False,
        "paperFoliaAcceptance": False, "clientAcceptance": False, "stageGatesPassed": False,
        "commitCreated": False, "push": False, "goalComplete": False,
        "limits": ["291 simple test methods inventoried, not executed.",
                   "473 current build inputs archived; no compiled outputs or Java reports exist for this batch.",
                   str(guard_verification["purePythonPassed"]) + " pure-Python guard cases passed; "
                   + str(guard_verification["nativeProcessNotRun"]) + " native Windows process cases remain unexecuted.",
                   "Java execution also requires a current complete passing native process-guard report.",
                   "Resource admission remains three stable 1000 MiB physical and commit samples, no other Java.",
                   "No other task processes, prior failure evidence or JVM dumps were removed."]})
    print(json.dumps({"archived": str(DESTINATION), "testsInventoried": selection["testCount"],
                      "javaExecuted": False, "checksPassed": True}))


if __name__ == "__main__":
    main()
