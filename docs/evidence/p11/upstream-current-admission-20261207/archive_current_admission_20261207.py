"""Bind the resource denial to the current selected inputs without starting Java."""
from datetime import datetime, timezone
import hashlib
import importlib.util
import json
from pathlib import Path


ROOT = Path(__file__).resolve().parents[2]
WORK = Path(__file__).resolve().parent
LABEL = "upstream-current-21-20261207a"
PRIOR = ROOT / "docs/evidence/p11/upstream-request-snapshot-20261206"
DESTINATION = ROOT / "docs/evidence/p11/upstream-current-admission-20261207"


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def digest(path):
    checksum = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(65536), b""):
            checksum.update(chunk)
    return checksum.hexdigest()


def read(path):
    return json.loads(path.read_text(encoding="utf-8-sig"))


def save(path, value):
    path.write_text(json.dumps(value, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")


def main():
    require(not DESTINATION.exists(), "Never overwrite evidence")
    receipt_path = WORK / (LABEL + "-admission.json")
    receipt = read(receipt_path)
    require(receipt["status"] == "resource-blocked" and receipt["jvmStarted"] is False
            and receipt["sourceSnapshotCreated"] is False, "Unexpected execution state")
    require(not (WORK / LABEL).exists(), "Unexpected execution directory")
    specification = importlib.util.spec_from_file_location("admission_inventory", WORK / "run.py")
    inventory = importlib.util.module_from_spec(specification)
    specification.loader.exec_module(inventory)
    hashes = inventory.input_hashes(ROOT)
    require(hashes == read(PRIOR / "source-hashes.json"), "Build inputs changed")
    selected = inventory.selection(ROOT)
    previous = read(PRIOR / "selection.json")
    require(json.loads(json.dumps(selected)) ==
            {key: value for key, value in previous.items() if key != "sourceHashes"}, "Test identities changed")
    binding = hashlib.sha256(json.dumps(hashes, sort_keys=True, separators=(",", ":")).encode("utf-8")).hexdigest()
    require(binding == receipt["sourceManifestSha256"], "Admission binding differs")
    require(digest(WORK / "run.py") == receipt["driverSha256"], "Driver changed")
    inventory.require_process_guard_regression()
    samples = []
    with (WORK / "admission.jsonl").open(encoding="utf-8") as stream:
        for line in stream:
            sample = json.loads(line)
            if sample.get("attemptId") == receipt["attemptId"]:
                samples.append(sample)
    require(len(samples) == 4, "Unexpected sample count")
    for sample in samples:
        require(all(sample[key] == receipt[key] for key in
                    ("attemptId", "sourceManifestSha256", "driverSha256", "jdk", "label")), "Sample binding differs")
        require(sample["minimumPhysicalMiB"] == 1000 and sample["minimumCommitMiB"] == 1000
                and sample["minimumDiskMiB"] == 1024 and sample["requiredStableSamples"] == 3
                and sample["sampleIntervalSeconds"] == 5, "Thresholds changed")
        require(sample["ready"] is False and sample["stableSamples"] == 0
                and not sample["otherJavaProcesses"], "Unexpected admission result")
        require(sample["physicalMiB"] < 1000 and sample["commitMiB"] < 1000, "Unexpected denial reason")
    prior_manifest = read(PRIOR / "manifest.json")
    for name, expected in prior_manifest.items():
        require(digest(PRIOR / name) == expected, "Historical archive changed: " + name)
    require(hashes == inventory.input_hashes(ROOT), "Inputs changed during verification")
    DESTINATION.mkdir(parents=True)
    (DESTINATION / "admission.json").write_bytes(receipt_path.read_bytes())
    save(DESTINATION / "samples.json", samples)
    save(DESTINATION / "source-hashes.json", hashes)
    (DESTINATION / "selection.json").write_bytes((PRIOR / "selection.json").read_bytes())
    (DESTINATION / "archive_current_admission_20261207.py").write_bytes(Path(__file__).read_bytes())
    save(DESTINATION / "summary.json", {
        "recordedAt": datetime.now(timezone.utc).isoformat(), "localDate": "2026-12-07", "timezone": "Asia/Shanghai",
        "status": "resource-blocked", "passed": False, "attemptId": receipt["attemptId"], "label": LABEL,
        "javaCompilationExecuted": False, "javaTestsExecuted": False, "jvmStarted": False, "mavenStarted": False,
        "sourceSnapshotCreated": False, "executionDirectoryCreated": False, "thresholdsLowered": False,
        "otherTaskProcessesTerminated": False, "phaseGatesChanged": False, "currentNativeGuardRetested": False,
        "sourceInputsMatched": len(hashes), "selectedTests": selected["testCount"], "selectedClasses": len(selected["classes"]),
        "exactCasesUnchanged": True, "sourceManifestSha256": binding, "driverSha256": receipt["driverSha256"],
        "guardPrerequisite": "Existing complete 11-case report and both script hashes checked; no new native tests executed.",
        "sampleCount": len(samples), "physicalMiBSamples": [sample["physicalMiB"] for sample in samples],
        "commitMiBSamples": [sample["commitMiB"] for sample in samples], "priorArchiveFilesVerified": len(prior_manifest),
        "nextRequired": ["Both physical and commit headroom at least 1000 MiB for three five-second samples, disk at least 1024 MiB and no other Java",
                         "New-label serial current-source Java21 compilation and exact tests", "Independent Java25 and full matrix"],
    })
    save(DESTINATION / "manifest.json", {path.name: digest(path) for path in sorted(DESTINATION.iterdir()) if path.is_file()})
    for name, expected in read(DESTINATION / "manifest.json").items():
        require(digest(DESTINATION / name) == expected, "Archive mismatch: " + name)
    print(json.dumps({"archive": str(DESTINATION), "status": receipt["status"], "inputsMatched": len(hashes),
                      "selectedTests": selected["testCount"], "samples": len(samples), "javaOrMavenStarted": False}))


if __name__ == "__main__":
    main()
