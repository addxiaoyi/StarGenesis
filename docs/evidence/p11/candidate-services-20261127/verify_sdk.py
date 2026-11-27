"""Compare the complete integration SDK class set and bytes to a packaged plugin."""
from pathlib import Path
import argparse
import hashlib
import json
import zipfile


def verify(plugin, sdk):
    sha = lambda data: hashlib.sha256(data).hexdigest()
    with zipfile.ZipFile(plugin) as host, zipfile.ZipFile(sdk) as library:
        names = sorted(n for n in library.namelist() if n.endswith('.class'))
        expected = sorted(n for n in host.namelist()
                          if n.startswith('dev/stargenesis/integrations/') and n.endswith('.class'))
        assert names == expected and names
        assert all(library.read(n) == host.read(n) for n in names)
        return {'plugin_sha256': sha(plugin.read_bytes()), 'sdk_sha256': sha(sdk.read_bytes()),
                'sdk_module': 'stargenesis-integrations', 'class_count': len(names),
                'all_classes_byte_identical': True,
                'classes': {n: sha(library.read(n)) for n in names},
                'manifest': library.read('META-INF/MANIFEST.MF').decode()}


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--plugin', type=Path, required=True)
    parser.add_argument('--sdk', type=Path, required=True)
    parser.add_argument('--record', type=Path, required=True)
    args = parser.parse_args()
    result = verify(args.plugin, args.sdk)
    recorded = json.loads(args.record.read_text())
    assert result == {k: v for k, v in recorded.items() if k != 'checked_at'}
    print(json.dumps({'all_classes_byte_identical': True, 'class_count': result['class_count']}))
