import hashlib
from pathlib import Path
import tempfile
import unittest
import zipfile
from prepare_cookery_api import extract_locked, verify_blob


class CookerySourceTest(unittest.TestCase):
    def test_raw_git_bytes_are_required_and_line_ending_changes_are_rejected(self):
        raw = b'class Recipe {}\r\n'
        expected = hashlib.sha1(b'blob ' + str(len(raw)).encode() + b'\0' + raw).hexdigest()
        self.assertEqual(raw, verify_blob(raw, expected))
        for altered in (raw.replace(b'\r\n', b'\n'), raw + b'x', raw[:-1]):
            with self.assertRaises(ValueError): verify_blob(altered, expected)

    def test_archive_traversal_symlinks_and_corruption_cannot_enter_build_sources(self):
        with tempfile.TemporaryDirectory() as folder:
            root=Path(folder)
            for name in ('../escape.java', '/escape.java', 'C:/escape.java', 'safe.java'):
                path=root/'source.zip'
                with zipfile.ZipFile(path,'w') as archive:
                    info=zipfile.ZipInfo('SenLuo_Plugin-'+'a'*40+'/'+name)
                    if name=='safe.java': info.external_attr=(0o120777 << 16)
                    archive.writestr(info,b'bad')
                lock={'repository':'addxiaoyi/SenLuo_Plugin','revision':'a'*40,'files':{name:'0'*40}}
                with self.assertRaises(ValueError): extract_locked(root/'build',lock,archive_path=path)
            self.assertFalse((root/'escape.java').exists())

    def test_archive_root_follows_the_locked_repository_without_changing_fork_sources(self):
        raw = b'actual upstream source'
        digest = hashlib.sha1(b'blob ' + str(len(raw)).encode() + b'\0' + raw).hexdigest()
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            for repository in ('addxiaoyi/SenLuo_Plugin', 'Nicoppara/KaleidoscopeCookery_Plugin'):
                archive_path = root / 'source.zip'
                basename = repository.split('/')[1]
                with zipfile.ZipFile(archive_path, 'w') as archive:
                    archive.writestr(basename + '-' + 'a' * 40 + '/locked.java', raw)
                    archive.writestr(basename + '-' + 'a' * 40 + '/extra.java', b'unlocked')
                lock = {'repository': repository, 'revision': 'a' * 40, 'files': {'locked.java': digest}}
                destination = root / basename
                extract_locked(destination, lock, archive_path=archive_path)
                self.assertEqual(raw, (destination / 'locked.java').read_bytes())
                self.assertFalse((destination / 'extra.java').exists())

    def test_invalid_archive_repository_and_revision_are_rejected(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            archive_path = root / 'source.zip'
            with zipfile.ZipFile(archive_path, 'w'):
                pass
            for repository, revision in (('../escape', 'a' * 40), ('owner/../escape', 'a' * 40),
                                         ('owner/repo\\escape', 'a' * 40), ('owner/repo', '../escape'),
                                         ('owner/repo', None), (None, 'a' * 40)):
                lock = {'repository': repository, 'revision': revision, 'files': {}}
                with self.assertRaisesRegex(ValueError, 'Unsafe source repository or revision'):
                    extract_locked(root / 'build', lock, archive_path=archive_path)

    def test_archive_with_unexpected_repository_root_is_not_accepted(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            raw = b'actual upstream source'
            archive_path = root / 'source.zip'
            with zipfile.ZipFile(archive_path, 'w') as archive:
                archive.writestr('SenLuo_Plugin-' + 'a' * 40 + '/locked.java', raw)
            lock = {'repository': 'Nicoppara/KaleidoscopeCookery_Plugin', 'revision': 'a' * 40,
                    'files': {'locked.java': hashlib.sha1(b'blob ' + str(len(raw)).encode() + b'\0' + raw).hexdigest()}}
            with self.assertRaises(KeyError):
                extract_locked(root / 'build', lock, archive_path=archive_path)

    def test_unlisted_local_sources_are_not_extracted(self):
        with tempfile.TemporaryDirectory() as folder:
            root=Path(folder); source=root/'source';source.mkdir()
            raw=b'actual upstream source'
            (source/'locked.java').write_bytes(raw);(source/'extra.java').write_text('extra')
            lock={'files':{'locked.java':hashlib.sha1(b'blob '+str(len(raw)).encode()+b'\0'+raw).hexdigest()}}
            extract_locked(root/'build',lock,source_dir=source)
            self.assertEqual(raw,(root/'build/locked.java').read_bytes())
            self.assertFalse((root/'build/extra.java').exists())


if __name__=='__main__': unittest.main()
