import contextlib
import io
import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import zipfile

import backup_database as backup


class BackupTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name).resolve()
        self.output = self.root / 'backups'
        self.source = self.root / 'test.mv.db'
        self.source.write_bytes(b'demo' * 100)
        self.h2 = ['h2', '--source', self.source, '--stopped', '--output', self.output]
        self.config = self.root / 'private.cnf'
        self.config.write_text('[client]\npassword=dummy-secret\n')
        self.config.chmod(0o600)
        self.mysql = ['mysql', '--defaults-file', self.config, '--output', self.output]

    def cli(self, *args, fails=False):
        out, err = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            if fails:
                with self.assertRaises(SystemExit) as failure:
                    backup.main(list(map(str, args)))
                self.assertNotEqual(failure.exception.code, 0)
            else:
                backup.main(list(map(str, args)))
        self.assertNotIn('dummy-secret', out.getvalue() + err.getvalue())
        return out.getvalue().strip()

    def test_private_archive_roundtrip_never_overwrites(self):
        path = Path(self.cli(*self.h2))
        self.assertEqual(0o600, path.stat().st_mode & 0o777)
        self.assertEqual(400, json.loads(self.cli('verify', path))['size'])
        target = self.root / 'new.mv.db'
        self.cli('extract', path, '--to', target)
        self.assertEqual(self.source.read_bytes(), target.read_bytes())
        self.assertEqual(0o600, target.stat().st_mode & 0o777)
        target.write_bytes(b'keep me')
        self.cli('extract', path, '--to', target, fails=True)
        self.assertEqual(b'keep me', target.read_bytes())

    def test_bad_digest_is_rejected_before_publish(self):
        path = Path(self.cli(*self.h2))
        info = backup.verify(path)
        with zipfile.ZipFile(path, 'w') as archive:
            archive.writestr('manifest.json', json.dumps(info))
            archive.writestr(backup.H2, b'x' * info['size'])
        self.cli('verify', path, fails=True)
        target = self.root / 'new.mv.db'
        self.cli('extract', path, '--to', target, fails=True)
        self.assertFalse(target.exists())

    def test_locked_empty_or_unconfirmed_h2_never_publishes(self):
        self.cli('h2', '--source', self.source, '--output', self.output, fails=True)
        with patch.object(backup.fcntl, 'lockf', side_effect=BlockingIOError):
            self.cli(*self.h2, fails=True)
        self.source.write_bytes(b'')
        self.cli(*self.h2, fails=True)
        self.assertEqual([], list(self.output.iterdir()))

    def test_rotation_is_opt_in_and_scoped_to_source(self):
        first = Path(self.cli(*self.h2))
        second = Path(self.cli(*self.h2))
        other = self.root / 'other.mv.db'
        other.write_bytes(b'other')
        another = Path(self.cli('h2', '--source', other, '--stopped', '--output', self.output))
        link = first.with_name(first.name[:-16] + '000000000000.zip')
        link.symlink_to(another)
        self.cli(*self.h2, '--keep', '0', fails=True)
        self.assertTrue(first.is_file())
        latest = Path(self.cli(*self.h2, '--keep', '2'))
        self.assertEqual({second, latest, another, link}, set(self.output.iterdir()))

    def install_fake_clients(self):
        docker = self.root / 'docker'
        docker.write_text("""#!/bin/sh
test "$1 $2 $3 $4" = "compose exec -T db" || exit 1
shift 4
export MYSQL_USER=fixture MYSQL_PASSWORD=dummy-secret
exec "$@"
""")
        dump = self.root / 'mysqldump'
        dump.write_text("""#!/bin/sh
case "$*" in *dummy-secret*) exit 1 ;; esac
case "$1" in
  --user=fixture) test "$MYSQL_PWD" = dummy-secret || exit 1 ;;
  --defaults-file=*) test "$2" = --no-login-paths || exit 1 ;;
  *) exit 1 ;;
esac
case "$*" in
  *--no-data*)
    echo 'CREATE TABLE `users` (id INT);'
    echo 'CREATE TABLE `movies` (id INT);'
    if test "$SCHEMA" != old; then
      echo 'CREATE TABLE `SPRING_SESSION` (id INT);'
      echo 'CREATE TABLE `spring_session_attributes` (id INT);'
    fi ;;
  *--single-transaction*)
    if test "$SCHEMA" != old; then
      case "$*" in *--ignore-table=cinematch.SPRING_SESSION*) ;; *) exit 1 ;; esac
      case "$*" in *--ignore-table=cinematch.spring_session_attributes*) ;; *) exit 1 ;; esac
    fi
    echo 'INSERT INTO users VALUES(3);'
    if test "$SCHEMA" = interrupted; then echo dummy-secret >&2; exit 2; fi ;;
  *) exit 1 ;;
esac
""")
        docker.chmod(0o700)
        dump.chmod(0o700)
        # Never fall through to the host's Docker or MySQL installation.
        (self.root / 'sh').symlink_to('/bin/sh')
        env = patch.dict(os.environ, PATH=str(self.root), SCHEMA='new')
        env.start()
        self.addCleanup(env.stop)

    def test_compose_and_private_config_keep_session_schema_only(self):
        self.install_fake_clients()
        for command in [self.mysql, ['compose', '--output', self.output]]:
            path = Path(self.cli(*command))
            with zipfile.ZipFile(path) as archive:
                sql = archive.read(backup.SQL)
                self.assertIn(b'CREATE TABLE `SPRING_SESSION`', sql)
                self.assertIn(b'INSERT INTO users', sql)
                self.assertNotIn(b'dummy-secret', sql)
        os.environ['SCHEMA'] = 'old'
        self.cli(*self.mysql)

    def test_interrupted_dump_and_public_config_do_not_rotate(self):
        self.install_fake_clients()
        previous = Path(self.cli(*self.mysql))
        self.config.chmod(0o644)
        self.cli(*self.mysql, '--keep', '1', fails=True)
        self.config.chmod(0o600)
        os.environ['SCHEMA'] = 'interrupted'
        self.cli(*self.mysql, '--keep', '1', fails=True)
        self.assertEqual([previous], list(self.output.iterdir()))


if __name__ == '__main__':
    unittest.main()
