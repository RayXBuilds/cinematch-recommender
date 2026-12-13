import unittest
from pathlib import Path
from tempfile import TemporaryDirectory
from zipfile import ZipFile

from check_web_bundle import STATIC, verify


class WebBundleTest(unittest.TestCase):
    def setUp(self):
        temp = TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.dist = Path(temp.name) / 'dist'
        self.jar = self.dist.parent / 'demo.jar'
        (self.dist / 'assets').mkdir(parents=True)
        (self.dist / 'index.html').write_bytes(b'index')
        (self.dist / 'assets/app.js').write_bytes(b'code')

    def package(self, files):
        with ZipFile(self.jar, 'w') as archive:
            archive.writestr('BOOT-INF/classes/application.yml', b'other')
            archive.writestr(STATIC + 'index.html', b'index')
            for path, contents in files:
                archive.writestr(STATIC + path, contents)

    def test_only_checks_bundled_web_files(self):
        self.package([('assets/app.js', b'code')])
        self.assertEqual(2, verify(self.jar, self.dist))

    def test_rejects_missing_stale_and_changed_assets(self):
        for reason, files in [('Missing', []), ('Unexpected', [('assets/old.js', b'code')]),
                              ('contents differ', [('assets/app.js', b'edit')])]:
            with self.subTest(reason=reason), self.assertRaisesRegex(ValueError, reason):
                self.package(files)
                verify(self.jar, self.dist)

    def test_rejects_duplicate_entries_even_with_identical_contents(self):
        with self.assertWarns(UserWarning):
            self.package([('assets/app.js', b'code')] * 2)
        with self.assertRaisesRegex(ValueError, 'Duplicate'):
            verify(self.jar, self.dist)
