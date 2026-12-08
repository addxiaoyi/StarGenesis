"""Build an isolated, unsigned non-SNAPSHOT StarGenesis release candidate."""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET
import zipfile
from datetime import datetime, timezone
from pathlib import Path

from process_guard import run_checked


MODULES = (
    "stargenesis-api",
    "stargenesis-design",
    "stargenesis-sim",
    "stargenesis-integrations",
    "stargenesis-paper",
)
PROFILES = {
    "helstera-bridge": ("stargenesis-helstera", "StarGenesisHelstera"),
    "craftengine-bridge": ("stargenesis-craftengine", "StarGenesisCraftEngine"),
    "cookery-bridge": ("stargenesis-cookery", "StarGenesisCookery"),
}
DEPENDENCY_INPUTS = {
    "helstera": ("prepare_helstera_api.py", "helstera-api-lock.json",
                 "patches/helstera-owned-visuals.patch", "patches/HELSTERA-LICENSE.txt"),
    "craftengine": ("prepare_craftengine_api.py", "craftengine-api-lock.json"),
    "cookery": ("prepare_cookery_api.py", "cookery-api-lock.json", "cookery-api.init.gradle"),
}
JVM_DIAGNOSTIC_NAME = re.compile(r"(?:hs_err_pid[0-9]+\.(?:log|mdmp)|replay_pid[0-9]+\.log|java_pid[0-9]+\.hprof)")
BUILD_TOOL_INPUTS = ("build_release_candidate.py", "process_guard.py")


def normalized_profiles(profiles: tuple[str, ...] | list[str]) -> tuple[str, ...]:
    if any(profile not in PROFILES for profile in profiles):
        raise ValueError("Unknown optional release profile")
    return tuple(profile for profile in PROFILES if profile in profiles)


def selected_modules(profiles=()) -> tuple[str, ...]:
    return (*MODULES, *(PROFILES[profile][0] for profile in normalized_profiles(profiles)))


def dependencies_for(profiles) -> tuple[str, ...]:
    profiles = normalized_profiles(profiles)
    return tuple(name for name in DEPENDENCY_INPUTS
                 if name + "-bridge" in profiles or (name == "craftengine" and "cookery-bridge" in profiles))


def java_environment(java: Path) -> dict[str, str]:
    environment = os.environ.copy()
    environment["JAVA_HOME"] = str(java.parent.parent)
    environment["PATH"] = str(java.parent) + os.pathsep + environment.get("PATH", "")
    environment.setdefault("MAVEN_OPTS", "-Xms16m -Xmx384m -XX:MaxMetaspaceSize=192m -XX:+UseSerialGC -XX:ActiveProcessorCount=2")
    return environment
VERSION_PATTERN = re.compile(
    r"^(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)"
    r"(?:-((?:0|[1-9]\d*|\d*[A-Za-z-][0-9A-Za-z-]*)"
    r"(?:\.(?:0|[1-9]\d*|\d*[A-Za-z-][0-9A-Za-z-]*))*))?"
    r"(?:\+[0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*)?$"
)


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def tree_sha256(root: Path) -> str:
    digest = hashlib.sha256()
    for path in sorted(item for item in root.rglob("*") if item.is_file()):
        relative = path.relative_to(root).as_posix().encode("utf-8")
        digest.update(len(relative).to_bytes(4, "big"))
        digest.update(relative)
        with path.open("rb") as stream:
            for chunk in iter(lambda: stream.read(1024 * 1024), b""):
                digest.update(chunk)
    return digest.hexdigest()


def git_provenance(root: Path) -> dict[str, object]:
    try:
        revision = subprocess.run(
            ["git", "rev-parse", "--verify", "HEAD"], cwd=root, check=True,
            capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=15,
        ).stdout.strip()
        status = subprocess.run(
            ["git", "status", "--porcelain=v1", "--untracked-files=all"], cwd=root, check=True,
            capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=30,
        ).stdout
    except (OSError, subprocess.SubprocessError):
        return {"available": False, "reason": "Git metadata could not be read; sourceTreeSha256 remains authoritative."}
    return {
        "available": True,
        "revision": revision,
        "workingTreeClean": not status,
        "statusSha256": hashlib.sha256(status.encode("utf-8")).hexdigest(),
        "statusEntries": status.splitlines(),
    }


def validate_sbom(sbom: object, version: str, modules: tuple[str, ...]) -> dict[str, object]:
    if not isinstance(sbom, dict) or sbom.get("bomFormat") != "CycloneDX" or sbom.get("specVersion") != "1.6":
        raise RuntimeError("Release candidate SBOM is not CycloneDX 1.6")
    components = sbom.get("components")
    metadata = sbom.get("metadata")
    metadata_component = metadata.get("component") if isinstance(metadata, dict) else None
    if (not isinstance(components, list) or not components
            or not isinstance(metadata_component, dict)
            or metadata_component.get("group") != "dev.stargenesis"
            or metadata_component.get("name") != "stargenesis-parent"
            or metadata_component.get("version") != version
            or type(sbom.get("version")) is not int or sbom["version"] < 1):
        raise RuntimeError("Release candidate SBOM is missing its versioned reactor metadata or components")
    project_entries = [
        component for component in components
        if isinstance(component, dict)
        and component.get("group") == "dev.stargenesis"
        and isinstance(component.get("name"), str)
        and component["name"].startswith("stargenesis-")
    ]
    project_components = {component["name"]: component for component in project_entries}
    missing = set(modules) - project_components.keys()
    unexpected = project_components.keys() - set(modules)
    wrong_version = [name for name in set(modules) & project_components.keys()
                     if project_components[name].get("version") != version]
    if missing or unexpected or wrong_version or len(project_components) != len(project_entries):
        raise RuntimeError(
            "Release candidate SBOM module set/version mismatch: "
            f"missing={sorted(missing)}, unexpected={sorted(unexpected)}, wrongVersion={sorted(wrong_version)}"
        )
    return {"format": sbom["bomFormat"], "specVersion": sbom["specVersion"], "components": len(components)}


def path_label(path: Path, root: Path) -> str:
    try:
        return str(path.relative_to(root))
    except ValueError:
        return str(path)


def guarded_command_evidence(log: Path, root: Path) -> dict[str, str]:
    guard = Path(str(log) + ".guard.json")
    if any(not path.is_file() or path.is_symlink() for path in (log, guard)):
        raise RuntimeError(f"Guarded command evidence is missing or linked: {log}")
    report = json.loads(guard.read_text(encoding="utf-8"))
    cleanup = report.get("cleanup") if isinstance(report, dict) else None
    if (not isinstance(report, dict) or report.get("passed") is not True
            or report.get("status") != "passed" or type(report.get("exitCode")) is not int
            or report["exitCode"] != 0 or not isinstance(cleanup, dict)
            or cleanup.get("emptyVerified") is not True
            or type(cleanup.get("activeProcessesBeforeCleanup")) is not int
            or cleanup["activeProcessesBeforeCleanup"] != 0):
        raise RuntimeError(f"Guarded command evidence does not prove clean completion: {guard}")
    return {"log": path_label(log, root), "logSha256": sha256(log),
            "guard": path_label(guard, root), "guardSha256": sha256(guard)}


def project_version(pom: Path) -> str:
    project = ET.parse(pom).getroot()
    version_element = project.find("{*}version")
    if version_element is None:
        raise RuntimeError(f"Could not find project version in {pom}")
    return version_element.text or ""


def set_reactor_version(pom: Path, version: str, root_pom: bool, expected_version: str) -> None:
    tree = ET.parse(pom)
    project = tree.getroot()
    version_element = project.find("{*}version") if root_pom else project.find("{*}parent/{*}version")
    if version_element is None or version_element.text != expected_version:
        raise RuntimeError(f"Reactor version in {pom} does not match {expected_version}")
    version_element.text = version
    ET.register_namespace("", "http://maven.apache.org/POM/4.0.0")
    tree.write(pom, encoding="UTF-8", xml_declaration=True)


def copy_build_inputs(root: Path, destination: Path, profiles=()) -> None:
    modules = selected_modules(profiles)
    destination.mkdir(parents=True)
    for name in ("pom.xml", "mvnw", "mvnw.cmd", ".gitattributes"):
        source = root / name
        if source.is_file():
            shutil.copy2(source, destination / name)
    for name in (".mvn", *modules):
        source = root / name
        if not source.is_dir():
            raise RuntimeError(f"Release source directory is missing: {source}")
        def ignored(directory, names):
            excluded = {name for name in names if name in ("target", "__pycache__")}
            # Only incidental, regular diagnostics at a selected module root are
            # excluded. Resource fixtures, directories and links remain inputs.
            if source.name in modules and Path(directory) == source:
                excluded.update(name for name in names
                                if JVM_DIAGNOSTIC_NAME.fullmatch(name)
                                and not (source / name).is_symlink() and (source / name).is_file())
            return excluded
        shutil.copytree(source, destination / name, ignore=ignored)
    # Include the build driver and exact preparation inputs in the source tree commitment.
    for name in BUILD_TOOL_INPUTS:
        driver = root / "scripts" / name
        if not driver.is_file() or driver.is_symlink():
            raise RuntimeError(f"Required build tool input is missing or linked: {driver}")
        (destination / "scripts").mkdir(exist_ok=True)
        shutil.copy2(driver, destination / "scripts" / name)
    for dependency in dependencies_for(profiles):
        for name in DEPENDENCY_INPUTS[dependency]:
            source = root / "scripts" / name
            if not source.is_file():
                raise RuntimeError(f"Locked dependency build input is missing: {source}")
            target = destination / "scripts" / name
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(source, target)


def test_totals(root: Path, modules=None) -> dict[str, int]:
    # This reactor uses Surefire's standard Java filename conventions. Bind clean
    # reports to that source inventory, so a filtered run cannot omit whole classes.
    selected = tuple(modules) if modules is not None else tuple(sorted(
        path.name for path in root.glob("stargenesis-*") if path.is_dir()))
    expected = {}
    for module in selected:
        classes = set()
        for source in sorted((root / module / "src/test/java").rglob("*.java")):
            name = source.stem
            if not (name.startswith("Test") or name.endswith(("Test", "Tests", "TestCase"))):
                continue
            package = re.search(r"^\s*package\s+([A-Za-z_$][\w$]*(?:\.[A-Za-z_$][\w$]*)*)\s*;",
                                source.read_text(encoding="utf-8"), re.MULTILINE)
            if package is None:
                raise RuntimeError(f"Cannot determine test class package: {source}")
            identity = package.group(1) + "." + name
            if identity in classes:
                raise RuntimeError(f"Duplicate test source class: {module}/{identity}")
            classes.add(identity)
        if not classes:
            raise RuntimeError(f"Selected module has no test source classes: {module}")
        expected[module] = classes
    reports = sorted(root.glob("stargenesis-*/target/surefire-reports/TEST-*.xml"))
    reports = [report for report in reports if report.relative_to(root).parts[0] in expected]
    if not reports:
        raise RuntimeError("Release candidate build produced no Surefire reports")
    totals = {key: 0 for key in ("tests", "failures", "errors", "skipped")}
    seen_suites, seen_cases = set(), set()
    observed = {module: set() for module in expected}
    for report in reports:
        module = report.relative_to(root).parts[0]
        try:
            suite = ET.parse(report).getroot()
        except ET.ParseError as failure:
            raise RuntimeError(f"Malformed Surefire report: {report}") from failure
        name = suite.get("name", "")
        outer_class = name.split("$", 1)[0]
        if suite.tag != "testsuite" or outer_class not in expected[module] or (module, name) in seen_suites:
            raise RuntimeError(f"Unexpected or duplicate Surefire suite: {report}")
        if any(child.tag not in ("properties", "testcase", "system-out", "system-err") for child in suite):
            raise RuntimeError(f"Unsupported Surefire suite structure: {report}")
        seen_suites.add((module, name))
        counts = {}
        for key in totals:
            value = suite.get(key, "")
            if re.fullmatch(r"0|[1-9][0-9]*", value) is None:
                raise RuntimeError(f"Invalid Surefire {key} count: {report}")
            counts[key] = int(value)
        cases = suite.findall("testcase")
        if not cases or counts["tests"] != len(cases):
            raise RuntimeError(f"Surefire executed case count mismatch: {report}")
        outcomes = {"failures": 0, "errors": 0, "skipped": 0}
        for case in cases:
            case_name = case.get("name", "")
            identity = (module, name, case_name)
            if case.get("classname") != name or not case_name.strip() or identity in seen_cases:
                raise RuntimeError(f"Invalid or duplicate Surefire test case: {report}")
            seen_cases.add(identity)
            # A retried/flaky failure is not a clean execution, even when its
            # final attempt passes and the suite-level counters are all zero.
            if any(child.tag not in ("failure", "error", "skipped", "system-out", "system-err") for child in case):
                raise RuntimeError(f"Unsupported or retried Surefire result: {report}")
            for key, tag in (("failures", "failure"), ("errors", "error"), ("skipped", "skipped")):
                outcomes[key] += len(case.findall(tag))
        if any(counts[key] != outcomes[key] for key in outcomes) or any(outcomes.values()):
            raise RuntimeError(f"Surefire outcomes do not show clean execution: {report}")
        observed[module].add(outer_class)
        for key in totals:
            totals[key] += counts[key]
    for module, classes in expected.items():
        missing = sorted(classes - observed[module])
        if missing:
            raise RuntimeError(f"Selected module has unexecuted test classes: {module}: {', '.join(missing[:8])}")
    return {"reports": len(reports), **totals}


def build_input_hashes(root: Path, profiles=()) -> dict[str, str]:
    # Reuse the exact input selection, including preparation scripts, while excluding
    # generated target/bytecode files. New or removed inputs must also be detected.
    with tempfile.TemporaryDirectory(prefix="sg-candidate-inputs-") as temporary:
        snapshot = Path(temporary) / "inputs"
        copy_build_inputs(root, snapshot, profiles)
        return {path.relative_to(snapshot).as_posix(): sha256(path)
                for path in sorted(snapshot.rglob("*")) if path.is_file()}


def verify_build_inputs(root: Path, profiles, expected: dict[str, str]) -> None:
    # This is an isolated copy: prior checkout diagnostics were never copied.
    # Reject new crash files before hashing, so source filtering cannot hide them.
    diagnostics = []
    try:
        for directory in (root, *(root / module for module in selected_modules(profiles))):
            for path in directory.iterdir():
                if (JVM_DIAGNOSTIC_NAME.fullmatch(path.name)
                        and (path.is_symlink() or path.is_file())):
                    diagnostics.append(path.relative_to(root).as_posix())
    except (OSError, RuntimeError) as failure:
        raise RuntimeError("Build inputs changed or could not be verified") from failure
    if diagnostics:
        raise RuntimeError("JVM diagnostic artifacts appeared during candidate construction: "
                           + ", ".join(sorted(diagnostics)[:8]))
    try:
        actual = build_input_hashes(root, profiles)
    except (OSError, RuntimeError) as failure:
        raise RuntimeError("Build inputs changed or could not be verified") from failure
    changed = sorted(name for name in set(expected) | set(actual) if expected.get(name) != actual.get(name))
    if changed:
        raise RuntimeError("Build inputs changed during candidate construction: " + ", ".join(changed[:8]))


def run_build(build_root: Path, java: Path, log: Path, fork_count: int, profiles=()) -> list[str]:
    wrapper = build_root / ("mvnw.cmd" if os.name == "nt" else "mvnw")
    command = [str(wrapper)] if os.name == "nt" else ["sh", str(wrapper)]
    command += ["-B", "-ntp", "-T1", f"-DforkCount={fork_count}",
                "-DargLine=-Xms16m -Xmx256m -XX:MaxMetaspaceSize=128m -XX:+UseSerialGC -XX:ActiveProcessorCount=2"]
    profiles = normalized_profiles(profiles)
    if profiles:
        command += ["-P" + ",".join(profiles)]
    command += ["clean", "verify"]
    environment = java_environment(java)
    print("$ " + subprocess.list2cmdline(command), flush=True)
    run_checked(command, build_root, environment, log, max_java_processes=1 + fork_count, timeout=3600)
    return command


def guard_java_version(java: Path, build_root: Path) -> str:
    log = build_root / "java-version.log"
    run_checked([str(java), "-Xmx32m", "-XX:+UseSerialGC", "-version"], build_root,
                java_environment(java), log, max_java_processes=1, timeout=30)
    return log.read_text(encoding="utf-8", errors="replace").strip()


def prepare_dependencies(build_root: Path, java: Path, profiles, inputs: Path | None = None) -> dict:
    required = dependencies_for(profiles)
    if not required:
        return {}
    # Short sibling paths also allow the actual upstream source tree on Windows hosts.
    directory = Path(tempfile.mkdtemp(prefix="rc-deps-", dir=build_root.parent)).resolve()
    if directory.parent != build_root.parent.resolve():
        raise RuntimeError("Dependency build directory escaped isolated workspace")
    result = {}
    for name in required:
        work = directory / name
        work.mkdir()
        script = build_root / "scripts" / DEPENDENCY_INPUTS[name][0]
        lock = build_root / "scripts" / DEPENDENCY_INPUTS[name][1]
        command = [sys.executable, str(script), "--work-dir", str(work)]
        if name == "helstera":
            command += ["--verify-runtime"]
        if inputs is not None:
            cached = (inputs / ("craftengine" if name == "craftengine" else name + ".zip")).resolve()
            if not cached.exists():
                raise RuntimeError(f"Locked dependency input is missing: {cached}")
            command += ["--source-dir" if name == "craftengine" else "--archive", str(cached)]
        print("Preparing actual " + name + " API from locked inputs", flush=True)
        run_checked(command, build_root, java_environment(java), work / "preparation-launch.log",
                    max_java_processes={"helstera": 2, "craftengine": 1, "cookery": 4}[name], timeout=3600)
        preparation = json.loads((work / "preparation.json").read_text(encoding="utf-8"))
        if preparation.get("sourceLockSha256") != sha256(lock):
            raise RuntimeError(f"Dependency preparation does not match source lock: {name}")
        result[name] = {"directory": work, "lock": lock, "preparation": preparation}
    return result


def verified_plugin(path: Path, version: str, module: str) -> None:
    if not path.is_file():
        raise RuntimeError(f"Selected release plugin is missing: {module}")
    with zipfile.ZipFile(path) as archive:
        descriptor = archive.read("plugin.yml").decode("utf-8")
        version_lines = [line for line in descriptor.splitlines() if re.match(r"^version[ \t]*:", line)]
        match = re.fullmatch(
            r"version[ \t]*:[ \t]*(?:'([^']*)'|\"([^\"]*)\"|([^#\s]+))[ \t]*(?:#.*)?",
            version_lines[0],
        ) if len(version_lines) == 1 else None
        if match is None or next(value for value in match.groups() if value is not None) != version:
            raise RuntimeError(f"Release plugin descriptor version mismatch: {module}")
        classes = [name for name in archive.namelist() if name.endswith(".class")]
        if not classes:
            raise RuntimeError(f"Selected plugin contains no classes: {module}")
        if any(name.startswith(("net/momirealms/", "net/kaleidoscope/", "dev/helstera/")) for name in classes):
            raise RuntimeError(f"Optional provider classes were bundled in {module}")
        if module != "stargenesis-paper":
            prefix = "dev/stargenesis/" + module.removeprefix("stargenesis-") + "/"
            if any(not name.startswith(prefix) for name in classes):
                raise RuntimeError(f"Optional bridge includes classes outside its own package: {module}")


def main() -> None:
    for stream in (sys.stdout, sys.stderr):
        if hasattr(stream, "reconfigure"):
            stream.reconfigure(errors="replace")
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--version", default="4.0.0-rc.1", help="Non-SNAPSHOT semantic version")
    parser.add_argument("--java", default="java", help="Java 21 executable or path")
    parser.add_argument("--output-directory", type=Path,
                        help="Output directory, defaulting to .work/releases/<version>")
    parser.add_argument("--evidence-file", type=Path,
                        help="New evidence JSON, defaulting to docs/evidence/p11/release-candidate-<version>.json")
    parser.add_argument("--fork-count", type=int, choices=(0, 1), default=1,
                        help="Surefire JVM forks: 1 normally, 0 for memory-constrained verification; tests always run")
    parser.add_argument("--profile", action="append", choices=tuple(PROFILES), default=[],
                        help="Optional bridge to include; repeat to select more than one")
    parser.add_argument("--dependency-inputs", type=Path,
                        help="Optional verified input cache: helstera.zip, cookery.zip, craftengine/ artifacts; APIs are still rebuilt/verified")
    args = parser.parse_args()

    if not VERSION_PATTERN.fullmatch(args.version) or "SNAPSHOT" in args.version.upper():
        parser.error("--version must be a non-SNAPSHOT semantic version")
    java_value = shutil.which(args.java) if not Path(args.java).is_absolute() else str(Path(args.java).resolve())
    if java_value is None:
        parser.error(f"Java executable not found: {args.java}")
    java = Path(java_value).resolve()
    root = Path(__file__).resolve().parents[1]
    stamp = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    build_root = root / ".work" / f"release-build-{args.version}-{stamp}"
    output = args.output_directory or Path(".work") / "releases" / args.version
    output = (root / output).resolve() if not output.is_absolute() else output.resolve()
    evidence = args.evidence_file or Path("docs/evidence/p11") / f"release-candidate-{args.version}.json"
    evidence = (root / evidence).resolve() if not evidence.is_absolute() else evidence.resolve()
    if output.exists():
        parser.error(f"Release output directory already exists: {output}")
    if build_root.exists():
        parser.error(f"Release build directory already exists: {build_root}")
    if evidence.exists():
        parser.error(f"Release evidence already exists: {evidence}")

    profiles = normalized_profiles(args.profile)
    modules = selected_modules(profiles)
    vcs = git_provenance(root)
    copy_build_inputs(root, build_root, profiles)
    source_version = project_version(build_root / "pom.xml")
    source_tree_hash = tree_sha256(build_root)
    set_reactor_version(build_root / "pom.xml", args.version, True, source_version)
    for module in modules:
        set_reactor_version(build_root / module / "pom.xml", args.version, False, source_version)

    expected_inputs = build_input_hashes(build_root, profiles)
    dependencies = prepare_dependencies(build_root, java, profiles,
                                        args.dependency_inputs.resolve() if args.dependency_inputs else None)
    verify_build_inputs(build_root, profiles, expected_inputs)
    build_log = build_root / "release-verify.log"
    build_command = run_build(build_root, java, build_log, args.fork_count, profiles)
    verify_build_inputs(build_root, profiles, expected_inputs)
    tests = test_totals(build_root, modules)
    sbom_source = build_root / "target" / "sbom.json"
    jar_source = build_root / "stargenesis-paper" / "target" / f"stargenesis-paper-{args.version}.jar"
    if not sbom_source.is_file() or not jar_source.is_file():
        raise RuntimeError("Release candidate JAR or aggregate SBOM is missing")
    sbom = json.loads(sbom_source.read_text(encoding="utf-8"))
    sbom_summary = validate_sbom(sbom, args.version, modules)
    plugins = {"stargenesis-paper": (jar_source, "StarGenesis")}
    for profile in profiles:
        module, name = PROFILES[profile]
        plugins[module] = (build_root / module / "target" / f"{module}-{args.version}.jar", name)
    for module, (path, _) in plugins.items():
        verified_plugin(path, args.version, module)

    java_version = guard_java_version(java, build_root)
    verify_build_inputs(build_root, profiles, expected_inputs)
    guarded_logs = {"build": build_log, "javaVersion": build_root / "java-version.log"}
    for log in guarded_logs.values():
        guarded_command_evidence(log, build_root)
    for preparation in dependencies.values():
        guarded_command_evidence(preparation["directory"] / "preparation-launch.log", build_root)

    output.mkdir(parents=True)
    jar_output = output / f"StarGenesis-{args.version}.jar"
    sbom_output = output / "sbom.json"
    log_output = output / "release-verify.log"
    artifacts = {}
    for module, (path, name) in plugins.items():
        copied = output / f"{name}-{args.version}.jar"
        shutil.copy2(path, copied)
        artifacts[module] = {"file": path_label(copied, root), "sizeBytes": copied.stat().st_size, "sha256": sha256(copied)}
    shutil.copy2(sbom_source, sbom_output)
    guarded_commands = {}
    for name, source in guarded_logs.items():
        copied = output / source.name
        shutil.copy2(source, copied)
        shutil.copy2(Path(str(source) + ".guard.json"), Path(str(copied) + ".guard.json"))
        guarded_commands[name] = guarded_command_evidence(copied, root)
    dependency_evidence = {}
    for name, preparation in dependencies.items():
        folder = output / "dependency-evidence" / name
        folder.mkdir(parents=True)
        files = {}
        for path in sorted(preparation["directory"].iterdir()):
            if path.is_file() and path.suffix in (".json", ".log", ".xml"):
                copied = folder / path.name
                shutil.copy2(path, copied)
                files[path.name] = sha256(copied)
        shutil.copy2(preparation["lock"], folder / "source-lock.json")
        files["source-lock.json"] = sha256(folder / "source-lock.json")
        dependency_evidence[name] = {"preparation": preparation["preparation"],
                                     "directory": path_label(folder, root), "files": files,
                                     "guardedCommand": guarded_command_evidence(folder / "preparation-launch.log", root)}
    arguments = [Path(value).name if index == 0 or (index == 1 and build_command[0] == "sh") else value
                 for index, value in enumerate(build_command)]
    evidence_document = {
        "version": args.version,
        "builtAt": datetime.now(timezone.utc).isoformat(),
        "buildCommand": subprocess.list2cmdline(arguments),
        "buildArguments": arguments,
        "profiles": list(profiles),
        "modules": list(modules),
        "dependencyPreparation": dependency_evidence,
        "forkCount": args.fork_count,
        "javaVersion": java_version,
        "mavenOpts": java_environment(java)["MAVEN_OPTS"],
        "isolatedSourceCopy": True,
        "vcs": vcs,
        "sourceVersion": source_version,
        "sourceTreeSha256": source_tree_hash,
        "inputVerification": {
            "passed": True,
            "checkedAfter": ["dependencyPreparation", "build", "javaVersion"],
            "versionedInputHashes": expected_inputs,
            "scope": "Source bytes observed unchanged after dependency preparation, build, and Java-version checks; not an OS write lock or a proof against changes reverted between checks.",
        },
        "tests": tests,
        "artifact": {
            "file": path_label(jar_output, root),
            "sizeBytes": jar_output.stat().st_size,
            "sha256": sha256(jar_output),
        },
        "artifacts": artifacts,
        "sbom": {
            **sbom_summary,
            "file": path_label(sbom_output, root),
            "sha256": sha256(sbom_output),
        },
        "signed": False,
        "scope": "Unsigned release-candidate build from an isolated source copy. This is not a signed or production release.",
        "buildLog": path_label(log_output, root),
        "buildLogSha256": sha256(log_output),
        "guardedCommands": guarded_commands,
    }
    evidence.parent.mkdir(parents=True, exist_ok=True)
    with evidence.open("x", encoding="utf-8", newline="\n") as stream:
        stream.write(json.dumps(evidence_document, indent=2, ensure_ascii=False) + "\n")
    print(json.dumps(evidence_document, indent=2, ensure_ascii=False))


if __name__ == "__main__":
    try:
        main()
    except (OSError, RuntimeError, ET.ParseError, json.JSONDecodeError) as error:
        print(f"Release candidate build failed: {error}", file=sys.stderr)
        raise SystemExit(1)
