"""Archive fixed CI guard inputs and mock regressions without starting a JVM."""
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
DESTINATION = ROOT / "docs/evidence/p11/ci-process-guard-20261206"
PREVIOUS = ROOT / "docs/evidence/p11/upstream-cookery140-guard-20261206"
SUITES = {
    "test_run_ci_stage": 25,
    "test_settlement_process_lock_cleanup": 14,
    "test_signer_probe_results": 11,
}
DOCUMENTS = (
    "README.md", "docs/PROCESS_GUARD.md", "docs/UPSTREAM_INTEGRATIONS_20261206.md",
    "docs/RELEASE_CANDIDATE_BUILD.md", "docs/DEVELOPMENT_PLAN.md", "docs/ENGINEERING_COVERAGE.md",
    "docs/PHASE_STATUS.md", "docs/INTEGRATION_AUDIT.md",
)
INPUTS = (
    ".github/workflows/verify.yml", "pom.xml", "mvnw", "mvnw.cmd", ".gitattributes",
    ".mvn/wrapper/maven-wrapper.properties", "scripts/run_ci_stage.py", "scripts/test_run_ci_stage.py",
    "scripts/process_guard.py", "scripts/build_release_candidate.py", "scripts/check_boundaries.py",
    "scripts/test_settlement_process_lock.py", "scripts/test_settlement_process_lock_cleanup.py",
    "scripts/test_worker_directory_lock.py", "scripts/test_radio_journal_process_lock.py",
    "scripts/SettlementLockProbe.java", "scripts/WorkerDirectoryLockProbe.java",
    "scripts/test_release_artifact_signer.py", "scripts/test_signed_design_package_signer.py",
    "scripts/test_signer_probe_results.py", "scripts/probe_results.py",
    "scripts/ReleaseArtifactSigner.java", "scripts/SignedDesignPackageSigner.java",
    "scripts/prepare_helstera_api.py", "scripts/helstera-api-lock.json",
    "scripts/patches/helstera-owned-visuals.patch", "scripts/patches/HELSTERA-LICENSE.txt",
    "scripts/prepare_craftengine_api.py", "scripts/craftengine-api-lock.json",
    "scripts/prepare_cookery_api.py", "scripts/cookery-api-lock.json", "scripts/cookery-api.init.gradle",
    "stargenesis-api/pom.xml", "stargenesis-design/pom.xml", "stargenesis-sim/pom.xml",
    "stargenesis-integrations/pom.xml", "stargenesis-paper/pom.xml", "stargenesis-helstera/pom.xml",
    "stargenesis-craftengine/pom.xml", "stargenesis-cookery/pom.xml",
    "stargenesis-design/src/main/resources/examples/blueprint.json", *DOCUMENTS,
)


def digest(path):
    result = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            result.update(chunk)
    return result.hexdigest()


def read(path):
    return json.loads(path.read_text(encoding="utf-8-sig"))


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def main():
    require(not DESTINATION.exists(), "Never overwrite an evidence archive")
    source_hashes = {}
    for name in INPUTS:
        path = ROOT / name
        require(path.is_file() and not path.is_symlink(), "Missing or linked input: " + name)
        source_hashes[name] = digest(path)
    require(len(source_hashes) == len(INPUTS), "Duplicate input")
    previous_manifest = read(PREVIOUS / "manifest.json")
    for name, expected in previous_manifest.items():
        require(digest(PREVIOUS / name) == expected, "Historical archive changed: " + name)
    old_build_inputs = read(PREVIOUS / "source-hashes.json")
    specification = importlib.util.spec_from_file_location("ci_archive_inventory", WORK / "run.py")
    inventory = importlib.util.module_from_spec(specification)
    specification.loader.exec_module(inventory)
    selected = inventory.selection(ROOT)
    build_inputs = inventory.input_hashes(ROOT)
    require((selected["testCount"], len(selected["classes"]), len(build_inputs)) == (439, 18, 483),
            "Reviewed Java inventory changed")
    require(build_inputs == old_build_inputs, "Java build inputs differ from the historical batch")
    checks, logs = {}, {}
    sys.path.insert(0, str(ROOT / "scripts"))
    for module, expected_count in SUITES.items():
        suite = unittest.defaultTestLoader.loadTestsFromName(module)
        suite_log = io.StringIO()
        with redirect_stdout(suite_log), redirect_stderr(suite_log):
            result = unittest.TextTestRunner(stream=suite_log, verbosity=2).run(suite)
        checks[module] = {
            "passed": result.wasSuccessful() and result.testsRun == expected_count and not result.skipped,
            "tests": result.testsRun, "failures": len(result.failures), "errors": len(result.errors),
            "skipped": len(result.skipped), "log": module + ".log",
            "scope": "Mock/temp-file checks only; no native child, Java, javac or Maven was launched.",
        }
        logs[module + ".log"] = suite_log.getvalue()
    boundary_log = io.StringIO()
    with redirect_stdout(boundary_log), redirect_stderr(boundary_log):
        runpy.run_path(str(ROOT / "scripts/check_boundaries.py"), run_name="__main__")
    logs["boundaries.log"] = boundary_log.getvalue()
    checks["moduleBoundaries"] = {"passed": True}
    for name in INPUTS:
        if name.endswith(".py"):
            ast.parse((ROOT / name).read_text(encoding="utf-8"))
    ast.parse(Path(__file__).read_text(encoding="utf-8"))
    checks["pythonSyntax"] = {"passed": True}
    workflow = (ROOT / ".github/workflows/verify.yml").read_text(encoding="utf-8")
    import run_ci_stage
    stages = re.findall(r"^\s+- run: python scripts/run_ci_stage.py ([a-z-]+)$", workflow, re.MULTILINE)
    require(len(stages) == 9 and set(stages) == set(run_ci_stage.STAGE_LIMITS), "CI stage wiring differs")
    require("MAVEN_OPTS: '-Xms16m -Xmx384m -XX:MaxMetaspaceSize=192m -XX:+UseSerialGC -XX:ActiveProcessorCount=2'" in workflow,
            "CI Maven limits differ")
    require("target/ci-guards/**" in workflow and "if: always()" in workflow, "Failure artifacts not wired")
    require("python scripts/run_ci_stage.py build-release-candidate" not in workflow,
            "Nested candidate guard introduced")
    checks["workflowWiring"] = {"passed": True, "stages": stages,
                                "scope": "Static text checks; not a YAML parser or executed CI."}
    diff = subprocess.run(["git", "diff", "--check"], cwd=ROOT, capture_output=True, text=True)
    logs["git-diff-check.log"] = diff.stdout + diff.stderr
    checks["trackedWhitespace"] = {"passed": diff.returncode == 0, "exitCode": diff.returncode}
    defects, links, missing = [], [], []
    for name in INPUTS:
        if name.endswith(".patch"):
            continue
        text = (ROOT / name).read_text(encoding="utf-8-sig")
        for number, line in enumerate(text.splitlines(), 1):
            if line.rstrip(" \t") != line or re.match(r"^(?:<{7} |>{7} |={7}$)", line):
                defects.append([name, number])
    for name in DOCUMENTS:
        text = (ROOT / name).read_text(encoding="utf-8-sig")
        if name in ("docs/PHASE_STATUS.md", "docs/INTEGRATION_AUDIT.md"):
            patch = subprocess.check_output(["git", "diff", "--unified=0", "--", name], cwd=ROOT).decode()
            text = "\n".join(line[1:] for line in patch.splitlines() if line.startswith("+") and not line.startswith("+++"))
        for target in re.findall(r"\[[^\]]*\]\(([^)]+)\)", text):
            if target.startswith("#") or re.match(r"[A-Za-z][A-Za-z0-9+.-]*:", target):
                continue
            linked = ((ROOT / name).parent / target.split("#", 1)[0]).resolve()
            links.append([name, target])
            if not linked.is_file() and linked != DESTINATION / "summary.json":
                missing.append([name, target])
    checks["inputText"] = {"passed": not defects, "defects": defects}
    checks["localDocumentLinks"] = {"passed": not missing, "checked": len(links), "missing": missing}
    require(all(check["passed"] for check in checks.values()), "Lightweight regression failed: " + json.dumps(checks))
    require(source_hashes == {name: digest(ROOT / name) for name in INPUTS}, "Inputs changed during verification")
    require(inventory.input_hashes(ROOT) == build_inputs, "Java build inputs changed")
    DESTINATION.mkdir()

    def save(name, value):
        (DESTINATION / name).write_text(json.dumps(value, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")

    for name, text in logs.items():
        (DESTINATION / name).write_text(text, encoding="utf-8")
    with zipfile.ZipFile(DESTINATION / "source.zip", "x", compression=zipfile.ZIP_STORED) as archive:
        for name in INPUTS:
            archive.writestr(name, (ROOT / name).read_bytes())
    save("source-hashes.json", source_hashes)
    save("java-build-input-hashes.json", build_inputs)
    save("selection.json", selected)
    save("stage-limits.json", run_ci_stage.STAGE_LIMITS)
    copied = {}
    for path in sorted((WORK / "ci-guard-attempt1").iterdir()):
        require(path.is_file(), "Unexpected failure evidence directory")
        name = "attempt1-" + path.name
        (DESTINATION / name).write_bytes(path.read_bytes())
        copied[name] = digest(path)
    require(read(DESTINATION / "attempt1-result.json")["testExitCode"] == 1, "Prior failure missing")
    for path in sorted((WORK / "ci-guard-archive-attempt1").iterdir()):
        require(path.is_file(), "Unexpected archive-failure evidence directory")
        name = "archive-attempt1-" + path.name
        (DESTINATION / name).write_bytes(path.read_bytes())
        copied[name] = digest(path)
    (DESTINATION / "archive_ci_guard.py").write_bytes(Path(__file__).read_bytes())
    save("summary.json", {
        "createdAt": datetime.now(timezone.utc).isoformat(), "passed": False,
        "scope": "Fixed CI guard wiring, settlement probe cleanup and local signer VM options; Python mocks only.",
        "baseCommit": subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip(),
        "workingTree": "Existing uncommitted source retained; no commit or push.",
        "lightweightChecks": checks, "pythonTests": sum(checks[name]["tests"] for name in SUITES),
        "sourceFiles": len(source_hashes), "sourceZipSha256": digest(DESTINATION / "source.zip"),
        "sourcesUnchangedDuringChecks": True, "sourceZipIsArchivalOnly": True,
        "javaBuildInputsUnchangedFromPreviousArchive": True,
        "selectedJavaTests": 439, "selectedJavaClasses": 18, "javaBuildInputs": 483,
        "previousArchive": PREVIOUS.relative_to(ROOT).as_posix(),
        "previousManifestSha256": digest(PREVIOUS / "manifest.json"),
        "preservedFailedAttemptSha256": copied,
        "firstAttempt": "25 mock tests; 16 failed subtests and 9 errors from Windows TEMP short/long alias mismatch. Only test fixture canonicalization changed.",
        "guardNativeVerified": False, "windowsNativeExecuted": False, "linuxNativeExecuted": False,
        "ciExecuted": False, "javaCompiled": False, "javaTestsExecuted": False, "jvmStarted": False,
        "candidateBuilt": False, "fullMatrixRun": False, "serverAcceptance": False,
        "clientAcceptance": False, "stageGatesPassed": False, "commitCreated": False,
        "push": False, "goalComplete": False,
    })
    require(source_hashes == {name: digest(ROOT / name) for name in INPUTS}, "Inputs changed while archiving")
    save("manifest.json", {path.name: digest(path) for path in DESTINATION.iterdir() if path.is_file()})
    print(json.dumps({"archived": True, "path": str(DESTINATION), "pythonTests": 50,
                      "sourceFiles": len(source_hashes), "javaExecuted": False, "goalComplete": False}))


if __name__ == "__main__":
    main()
