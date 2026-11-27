"""Resolve CI artifact paths from the root POM and validate an optional release tag."""
import argparse
import json
from pathlib import Path
import re
import xml.etree.ElementTree as ET


def project_artifacts(pom, release_tag=None):
    root = ET.parse(pom).getroot()
    versions = root.findall('{http://maven.apache.org/POM/4.0.0}version')
    if len(versions) != 1 or versions[0].text is None:
        raise ValueError('The root POM must declare one explicit project version.')
    version = versions[0].text.strip()
    if not re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9_.+-]*', version):
        raise ValueError(f'Expected a literal project version, got {version!r}.')
    if release_tag is not None and (version.endswith('-SNAPSHOT') or release_tag != f'v{version}'):
        raise ValueError(f'Release tag {release_tag!r} must match a non-SNAPSHOT Maven version as v<version>.')
    plugin = f'stargenesis-paper/target/stargenesis-paper-{version}.jar'
    return {
        'PROJECT_VERSION': version,
        'STARGENESIS_PLUGIN_JAR': plugin,
        'STARGENESIS_SDK_JAR': f'stargenesis-integrations/target/stargenesis-integrations-{version}.jar',
        'SGDESIGN_VALIDATOR_JAR': plugin,
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--pom', type=Path, default=Path('pom.xml'))
    parser.add_argument('--release-tag')
    parser.add_argument('--github-env', type=Path)
    args = parser.parse_args()
    try:
        values = project_artifacts(args.pom, args.release_tag)
    except (ValueError, OSError, ET.ParseError) as error:
        parser.exit(1, f'{error}\n')
    if args.github_env:
        with args.github_env.open('a', encoding='utf-8') as output:
            for key, value in values.items():
                output.write(f'{key}={value}\n')
    print(json.dumps(values, indent=2))


if __name__ == '__main__':
    main()
