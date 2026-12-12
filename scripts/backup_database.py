#!/usr/bin/env python3
"""Create, verify or extract a private CineMatch database archive on macOS/Linux."""
import argparse
from contextlib import contextmanager
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import stat
import subprocess
import sys
import tempfile
from datetime import datetime, timezone
import zipfile
import zlib


FORMAT = 'cinematch.database.v1'
SQL, H2 = 'cinematch.sql', 'cinematch.mv.db'
SESSION_TABLES = {'spring_session', 'spring_session_attributes'}
CHUNK = 1024 * 1024


@contextmanager
def staging(destination):
    """Publish without replacing an existing file, even if two invocations race."""
    with tempfile.TemporaryDirectory(prefix='.cinematch-', dir=destination.parent) as folder:
        path = Path(folder) / 'part'
        path.touch(mode=0o600, exist_ok=False)
        yield path
        with path.open('rb') as file:
            os.fsync(file.fileno())
        os.link(path, destination)


def transfer(source, target=None, header=b''):
    digest = hashlib.sha256(header)
    if header:
        target.write(header)
    size = 0
    while chunk := source.read(CHUNK):
        if target is not None:
            target.write(chunk)
        size += len(chunk)
        digest.update(chunk)
    if not size:
        raise ValueError('备份内容为空')
    return size + len(header), digest.hexdigest()


def metadata(archive):
    if len(archive.infolist()) != 2 or archive.getinfo('manifest.json').file_size > 4096:
        raise ValueError('备份清单无效')
    info = json.loads(archive.read('manifest.json'))
    if (not isinstance(info, dict) or info.get('format') != FORMAT
            or info.get('file') not in (SQL, H2)
            or archive.getinfo(info['file']).file_size != info.get('size')):
        raise ValueError('备份格式或文件大小有误')
    return info


def verify(path, target=None):
    with zipfile.ZipFile(path) as archive:
        info = metadata(archive)
        with archive.open(info['file']) as source:
            size, digest = transfer(source, target)
        if (size, digest) != (info['size'], info.get('sha256')):
            raise ValueError('SHA-256 校验失败')
        return info


def dump_command(args):
    if args.mode == 'compose':
        # Use the db service account inside the container, never interpolate a secret into argv.
        command = ['docker', 'compose', 'exec', '-T', 'db', 'sh', '-ec',
                   'export MYSQL_PWD="$MYSQL_PASSWORD"; exec mysqldump --user="$MYSQL_USER" "$@"',
                   'cinematch-backup']
    else:
        config = args.defaults_file
        if not stat.S_ISREG(config.lstat().st_mode) or config.stat().st_mode & 0o077:
            raise ValueError('MySQL 配置必须为私有普通文件，请使用 chmod 600')
        if not re.fullmatch(r'[a-zA-Z0-9_]{1,64}', args.database):
            raise ValueError('数据库名称只支持字母、数字和下划线')
        command = ['mysqldump', '--defaults-file=' + str(config.resolve()), '--no-login-paths']
    return command + ['--no-tablespaces', '--set-gtid-purged=OFF', '--default-character-set=utf8mb4',
                      '--skip-add-drop-table', '--skip-add-locks', '--skip-lock-tables']


def mysql_dump(args, target):
    command = dump_command(args)
    io = dict(stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
    # Separate the DDL so that session tables survive restoration but login sessions do not.
    ddl = subprocess.run([*command, '--no-data', args.database], **io)
    if ddl.returncode:
        raise ValueError(f'数据库结构导出失败，退出码 {ddl.returncode}，请检查连接和权限')
    tables = re.findall(rb'(?im)^CREATE TABLE `([a-z0-9_]+)`', ddl.stdout)
    names = {name.decode('ascii') for name in tables}
    if not {'movies', 'users'}.issubset({name.lower() for name in names}):
        raise ValueError('未找到 CineMatch 核心表')
    skip = ['--ignore-table=' + args.database + '.' + name for name in sorted(names)
            if name.lower() in SESSION_TABLES]
    data = [*command, '--no-create-info', '--skip-triggers', '--single-transaction',
            '--quick', '--hex-blob', *skip, args.database]
    with subprocess.Popen(data, **io) as child:
        try:
            result = transfer(child.stdout, target, ddl.stdout + b'\n')
            if child.wait():
                raise ValueError(f'数据导出失败，退出码 {child.returncode}')
            return result
        except BaseException:
            if child.poll() is None:
                child.kill()
            raise


def h2_copy(path, target):
    if not path.name.endswith('.mv.db') or not stat.S_ISREG(path.lstat().st_mode):
        raise ValueError('请选择已停机 H2 的 .mv.db 普通文件')
    if path.with_name(path.name[:-6] + '.lock.db').exists():
        raise ValueError('发现 H2 锁文件，请确认数据库已正常关闭')
    with path.open('rb') as source:
        try:
            fcntl.lockf(source, fcntl.LOCK_SH | fcntl.LOCK_NB)
        except OSError as error:
            raise ValueError('无法锁定 H2 文件，请正常停止使用该库的进程') from error
        before = os.fstat(source.fileno())
        result = transfer(source, target)
        after = path.stat()
        if (not os.path.samestat(before, after) or before.st_mtime_ns != after.st_mtime_ns
                or before.st_size != after.st_size):
            raise ValueError('H2 文件在复制期间发生变化')
        return result


def prune(newest, prefix, keep):
    # Only touch earlier archives issued by this script for this source. Preserve unknown files.
    pattern = re.compile(re.escape(prefix) + r'\d{8}T\d{12}Z-[a-f0-9]{12}\.zip')
    valid = []
    for candidate in newest.parent.iterdir():
        if (not pattern.fullmatch(candidate.name) or candidate.name >= newest.name
                or not stat.S_ISREG(candidate.lstat().st_mode)):
            continue
        try:
            with zipfile.ZipFile(candidate) as archive:
                if metadata(archive).get('archive') == candidate.name:
                    valid.append(candidate)
        except (KeyError, ValueError, OSError, RuntimeError, zipfile.BadZipFile, zlib.error):
            continue
    for expired in sorted(valid, reverse=True)[keep - 1:]:
        expired.unlink()


def backup(args):
    if args.keep is not None and args.keep < 1:
        raise ValueError('--keep 须大于 0，省略时保留全部备份')
    args.output.mkdir(parents=True, mode=0o700, exist_ok=True)
    root = args.output.resolve()
    if root.stat().st_mode & 0o022:
        raise ValueError('备份目录不能允许组或其他用户写入')
    source = {'compose': Path.cwd(), 'mysql': args.defaults_file, 'h2': args.source}[args.mode]
    identity = str(source.resolve()) + '/' + args.database
    prefix = f'cinematch-{args.mode}-{hashlib.sha256(identity.encode()).hexdigest()[:16]}-'
    stamp = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%S%fZ')
    final = root / (prefix + stamp + '-' + secrets.token_hex(6) + '.zip')
    name = H2 if args.mode == 'h2' else SQL
    directory = os.open(root, os.O_RDONLY)
    try:
        fcntl.flock(directory, fcntl.LOCK_EX | fcntl.LOCK_NB)
        with staging(final) as part:
            with zipfile.ZipFile(part, 'w', compression=zipfile.ZIP_DEFLATED) as archive:
                with archive.open(name, 'w', force_zip64=True) as stream:
                    if args.mode == 'h2':
                        size, digest = h2_copy(args.source, stream)
                    else:
                        size, digest = mysql_dump(args, stream)
                info = dict(format=FORMAT, archive=final.name, file=name, size=size, sha256=digest)
                archive.writestr('manifest.json', json.dumps(info))
            verify(part)
        os.fsync(directory)
        if args.keep is not None:
            prune(final, prefix, args.keep)
    finally:
        os.close(directory)
    return final


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest='mode', required=True)
    for mode in ('compose', 'mysql', 'h2'):
        command = commands.add_parser(mode)
        command.set_defaults(source=None, defaults_file=None, database='cinematch')
        command.add_argument('--output', type=Path, required=True, help='专用备份目录')
        command.add_argument('--keep', type=int, help='该来源保留份数，默认全部保留')
        if mode == 'mysql':
            command.add_argument('--defaults-file', type=Path, required=True)
            command.add_argument('--database', default='cinematch')
        if mode == 'h2':
            command.add_argument('--source', type=Path, required=True)
            command.add_argument('--stopped', action='store_true', required=True,
                                 help='确认已正常停机')
    for mode in ('verify', 'extract'):
        command = commands.add_parser(mode)
        command.add_argument('archive', type=Path)
        if mode == 'extract':
            command.add_argument('--to', type=Path, required=True, help='新的输出文件，禁止覆盖')
    args = parser.parse_args(argv)
    try:
        if args.mode == 'verify':
            print(json.dumps(verify(args.archive)))
        elif args.mode == 'extract':
            with staging(args.to) as part, part.open('wb') as target:
                verify(args.archive, target)
            print(args.to)
        else:
            print(backup(args))
    except (OSError, ValueError, KeyError, RuntimeError, zipfile.BadZipFile, zlib.error) as error:
        parser.exit(1, f'备份操作失败，{error}\n')


if __name__ == '__main__':
    main()
