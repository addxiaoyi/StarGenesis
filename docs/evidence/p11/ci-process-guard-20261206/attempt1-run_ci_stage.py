"""Run one fixed CI stage under the shared resource and process ownership guard."""
from __future__ import annotations

import argparse
import os
from pathlib import Path
import sys

from build_release_candidate import (
    DEPENDENCY_INPUTS,
    MODULES,
    PROFILES,
    VERSION_PATTERN,
    guarded_command_evidence,
    java_environment,
    project_version,
)
from process_guard import run_checked


STAGE_LIMITS = {
    "prepare-helstera": (2, 3600),
    "prepare-craftengine": (1, 3600),
    "prepare-cookery": (4, 3600),
    "verify": (2, 3600),
    "settlement-lock": (2, 300),
    "worker-lock": (2, 300),
    "radio-lock": (2, 300),
    "release-signer": (1, 1200),
    "design-signer": (1, 1200),
}
LOCK_PROBES = {
    "settlement-lock": ("test_settlement_process_lock.py", "settlement-process-lock.json", "SettlementLockProbe.java"),
    "worker-lock": ("test_worker_directory_lock.py", "worker-directory-lock.json", "WorkerDirectoryLockProbe.java"),
    "radio-lock": ("test_radio_journal_process_lock.py", "radio-journal-process-lock.json", None),
}
TEST_JVM_ARGUMENT = (
    "-DargLine=-Xms16m -Xmx256m -XX:MaxMetaspaceSize=128m "
    "-XX:+UseSerialGC -XX:ActiveProcessorCount=2"
)


def _linked(path: Path) -> bool:
    return path.is_symlink() or (hasattr(path, "is_junction") and path.is_junction())


def _repository_path(root: Path, relative: str) -> Path:
    path = root / relative
    if not path.resolve().is_relative_to(root):
        raise ValueError(f"CI stage path escapes the repository: {relative}")
    current = root
    for part in path.relative_to(root).parts:
        current /= part
        if _linked(current):
            raise ValueError(f"CI stage path is linked: {relative}")
    return path


def _required_file(root: Path, relative: str) -> Path:
    path = _repository_path(root, relative)
    if not path.is_file():
        raise ValueError(f"Required CI stage input is missing or not a file: {relative}")
    return path


def _output_path(root: Path, relative: str, *, directory: bool = False) -> Path:
    path = _repository_path(root, relative)
    for parent in path.parents:
        if parent == root:
            break
        if parent.exists() and not parent.is_dir():
            raise ValueError(f"CI stage output parent is not a directory: {relative}")
    if path.exists() and (not directory or not path.is_dir()):
        raise ValueError(f"CI stage output already exists or is invalid: {relative}")
    return path


def _java_home() -> tuple[Path, Path]:
    value = os.environ.get("JAVA_HOME", "")
    if not value or not value.strip() or any(character in value for character in ("\0", "\r", "\n")):
        raise ValueError("JAVA_HOME must name an existing absolute JDK directory")
    home = Path(value)
    if not home.is_absolute():
        raise ValueError("JAVA_HOME must name an existing absolute JDK directory")
    home = home.resolve(strict=True)
    if not home.is_dir():
        raise ValueError("JAVA_HOME must name an existing absolute JDK directory")
    extension = ".exe" if os.name == "nt" else ""
    java = home / "bin" / ("java" + extension)
    compiler = home / "bin" / ("javac" + extension)
    for executable in (java, compiler):
        if not executable.is_file() or (os.name != "nt" and not os.access(executable, os.X_OK)):
            raise ValueError(f"JAVA_HOME is missing an executable JDK tool: {executable.name}")
    return home, java


def _maven_command(root: Path) -> list[str]:
    wrapper = _required_file(root, "mvnw.cmd" if os.name == "nt" else "mvnw")
    _required_file(root, ".mvn/wrapper/maven-wrapper.properties")
    return [str(wrapper)] if os.name == "nt" else ["sh", str(wrapper)]


def _plugin_jar(root: Path) -> Path:
    version = project_version(root / "pom.xml")
    if VERSION_PATTERN.fullmatch(version) is None:
        raise ValueError("Repository POM has an invalid plugin version")
    return _required_file(root, f"stargenesis-paper/target/stargenesis-paper-{version}.jar")


def stage_command(stage: str, root: Path, home: Path, java: Path) -> list[str]:
    if stage not in STAGE_LIMITS:
        raise ValueError(f"Unknown CI stage: {stage}")
    _required_file(root, "pom.xml")
    if stage.startswith("prepare-"):
        dependency = stage.removeprefix("prepare-")
        inputs = DEPENDENCY_INPUTS[dependency]
        for name in inputs:
            _required_file(root, "scripts/" + name)
        _maven_command(root)
        work = _output_path(root, ".work/" + dependency + "-api", directory=True)
        command = [sys.executable, str(root / "scripts" / inputs[0]), "--work-dir", str(work)]
        if dependency == "helstera":
            command.append("--verify-runtime")
        return command
    if stage == "verify":
        for module in (*MODULES, *(entry[0] for entry in PROFILES.values())):
            _required_file(root, module + "/pom.xml")
        return _maven_command(root) + [
            "-B", "-ntp", "-T1", "-DforkCount=1", TEST_JVM_ARGUMENT,
            "-Phelstera-bridge,craftengine-bridge,cookery-bridge", "verify",
        ]
    plugin = _plugin_jar(root)
    if stage in LOCK_PROBES:
        script_name, output_name, source_name = LOCK_PROBES[stage]
        script = _required_file(root, "scripts/" + script_name)
        if source_name is not None:
            _required_file(root, "scripts/" + source_name)
        output = _output_path(root, "target/" + output_name)
        return [sys.executable, str(script), "--java-home", str(home), "--plugin-jar", str(plugin), "--output", str(output)]
    _required_file(root, "scripts/probe_results.py")
    if stage == "release-signer":
        script = _required_file(root, "scripts/test_release_artifact_signer.py")
        _required_file(root, "scripts/ReleaseArtifactSigner.java")
        sbom = _required_file(root, "target/sbom.json")
        output = _output_path(root, "target/release-signer-smoke.json")
        return [sys.executable, str(script), "--java", str(java), "--plugin-jar", str(plugin),
                "--sbom", str(sbom), "--output", str(output)]
    script = _required_file(root, "scripts/test_signed_design_package_signer.py")
    _required_file(root, "scripts/SignedDesignPackageSigner.java")
    design = _required_file(root, "stargenesis-design/src/main/resources/examples/blueprint.json")
    output = _output_path(root, "target/signed-design-signer-smoke.json")
    return [sys.executable, str(script), "--java-home", str(home), "--java", str(java),
            "--plugin-jar", str(plugin), "--design", str(design), "--output", str(output)]


def run_stage(stage: str) -> dict[str, str]:
    if stage not in STAGE_LIMITS:
        raise ValueError(f"Unknown CI stage: {stage}")
    root = Path(__file__).resolve().parents[1]
    home, java = _java_home()
    command = stage_command(stage, root, home, java)
    log = _output_path(root, f"target/ci-guards/{stage}.log")
    _output_path(root, f"target/ci-guards/{stage}.log.guard.json")
    maximum_java, timeout = STAGE_LIMITS[stage]
    run_checked(command, root, java_environment(java), log, max_java_processes=maximum_java, timeout=timeout)
    return guarded_command_evidence(log, root)


def main(arguments: list[str] | None = None) -> dict[str, str]:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("stage", choices=tuple(STAGE_LIMITS))
    args = parser.parse_args(arguments)
    return run_stage(args.stage)


if __name__ == "__main__":
    try:
        main()
    except (OSError, RuntimeError, ValueError) as failure:
        print(f"CI stage refused or failed: {failure}", file=sys.stderr)
        raise SystemExit(1)
