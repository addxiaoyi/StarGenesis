"""Verify a documentation correction while preserving the prior review archive."""
from datetime import datetime, timezone
import hashlib
import importlib.util
import json
from pathlib import Path
import re
import subprocess


ROOT = Path(__file__).resolve().parents[2]
WORK = Path(__file__).resolve().parent
PRIOR = ROOT / "docs/evidence/p11/upstream-request-snapshot-20261206"
DESTINATION = ROOT / "docs/evidence/p11/upstream-request-snapshot-followup-20261207"
DOCUMENT = "docs/UPSTREAM_INTEGRATIONS_20261206.md"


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
    manifest = read(PRIOR / "manifest.json")
    for name, expected in manifest.items():
        require(digest(PRIOR / name) == expected, "Prior archive changed: " + name)
    selected = read(PRIOR / "selection.json")
    hashes = read(PRIOR / "source-hashes.json")
    specification = importlib.util.spec_from_file_location("followup_inventory", WORK / "run.py")
    inventory = importlib.util.module_from_spec(specification)
    specification.loader.exec_module(inventory)
    current_hashes = inventory.input_hashes(ROOT)
    require(current_hashes == hashes, "Current build inputs changed")
    require(json.loads(json.dumps(inventory.selection(ROOT))) ==
            {key: value for key, value in selected.items() if key != "sourceHashes"}, "Case inventory changed")
    require((selected["testCount"], len(selected["classes"]), len(hashes)) == (472, 18, 484), "Unexpected inventory")
    require(digest(WORK / "run.py") == read(PRIOR / "prepared.json")["driverSha256"], "Driver changed")
    reviewed = read(PRIOR / "review-input-hashes.json")
    changed = sorted(name for name, expected in reviewed.items() if digest(ROOT / name) != expected)
    require(changed == [DOCUMENT], "Unexpected review document drift")
    text = (ROOT / DOCUMENT).read_text(encoding="utf-8-sig")
    require("当前清单为472项" in text and "当前清单为462项" not in text, "Runbook count not corrected")
    require(not any(line.rstrip(" \t") != line for line in text.splitlines()), "Trailing whitespace")
    require(not re.search(r"(?m)^(?:<{7}|={7}|>{7})(?: |$)", text), "Conflict marker")
    links = 0
    for target in re.findall(r"\]\(([^)]+)\)", text):
        if re.match(r"[A-Za-z][A-Za-z0-9+.-]*:", target) or target.startswith("#"):
            continue
        destination = ((ROOT / DOCUMENT).parent / target.split("#", 1)[0]).resolve()
        require(destination.exists() or destination == DESTINATION / "summary.json", "Missing local document link")
        links += 1
    result = subprocess.run(["git", "diff", "--check"], cwd=ROOT, capture_output=True, text=True, timeout=20)
    require(result.returncode == 0, "Git diff check failed")
    document_hash = digest(ROOT / DOCUMENT)
    require(current_hashes == inventory.input_hashes(ROOT), "Inputs changed during verification")
    DESTINATION.mkdir(parents=True)
    (DESTINATION / "UPSTREAM_INTEGRATIONS_20261206.md").write_bytes((ROOT / DOCUMENT).read_bytes())
    (DESTINATION / "verify_request_snapshot_followup.py").write_bytes(Path(__file__).read_bytes())
    save(DESTINATION / "source-hashes.json", current_hashes)
    (DESTINATION / "diff-check.log").write_text(result.stdout + result.stderr, encoding="utf-8")
    save(DESTINATION / "summary.json", {
        "verifiedAt": datetime.now(timezone.utc).isoformat(), "localDate": "2026-12-07", "timezone": "Asia/Shanghai",
        "status": "documentation-corrected-java-unverified", "passed": False,
        "scope": "Correct the current runbook count from 462 to 472 without changing build inputs or test identities.",
        "javaCompilationExecuted": False, "javaTestsExecuted": False, "jvmStarted": False, "mavenStarted": False,
        "nativeAdmissionRetried": False, "phaseGatesChanged": False,
        "priorArchiveFilesVerified": len(manifest), "priorManifestSha256": digest(PRIOR / "manifest.json"),
        "sourceInputsMatched": len(current_hashes), "selectedTests": selected["testCount"],
        "selectedClasses": len(selected["classes"]), "exactCasesUnchanged": True,
        "priorReviewedFilesUnchanged": len(reviewed) - len(changed), "changedReviewedFiles": changed,
        "documentSha256": document_hash, "localDocumentLinksChecked": links, "gitDiffCheck": True,
        "resourceObservation": {"observedAt": "2026-12-07T18:42:31.8938270+08:00", "freePhysicalMiBRounded": 893,
                                "availableCommitMiBRounded": 794, "javaProcesses": 0, "isAdmissionReceipt": False},
        "nextRequired": ["Resource-admitted current Java compilation and exact tests", "Independent JDK25 and full matrix"],
    })
    save(DESTINATION / "manifest.json", {path.name: digest(path) for path in sorted(DESTINATION.iterdir()) if path.is_file()})
    for name, expected in read(DESTINATION / "manifest.json").items():
        require(digest(DESTINATION / name) == expected, "Followup file mismatch: " + name)
    require(digest(ROOT / DOCUMENT) == document_hash, "Document changed during archive")
    print(json.dumps({"archive": str(DESTINATION), "buildInputsMatched": len(hashes),
                      "testsUnchanged": selected["testCount"], "priorArchiveVerified": len(manifest),
                      "changedReviewDocuments": changed, "localLinksChecked": links, "javaOrMavenStarted": False}))


if __name__ == "__main__":
    main()
