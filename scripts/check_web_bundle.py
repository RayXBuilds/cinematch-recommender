"""Check the packaged Spring Boot assets against this build's Vite output."""
import argparse
from pathlib import Path
from zipfile import BadZipFile, ZipFile

ROOT = Path(__file__).resolve().parents[1]
STATIC = 'BOOT-INF/classes/static/'


def verify(jar, dist):
    if not (dist / 'index.html').is_file():
        raise ValueError(f'Missing {dist}/index.html. Run the frontend build first.')
    expected = {file.relative_to(dist).as_posix(): file for file in dist.rglob('*') if file.is_file()}
    seen = set()
    with ZipFile(jar) as archive:
        for entry in archive.infolist():
            if entry.is_dir() or not entry.filename.startswith(STATIC):
                continue
            path = entry.filename[len(STATIC):]
            if path in seen:
                raise ValueError(f'Duplicate static file in JAR: {path}')
            seen.add(path)
            if path not in expected:
                raise ValueError(f'Unexpected static file in JAR: {path}. Run a clean build.')
            file = expected[path]
            if entry.file_size != file.stat().st_size or archive.read(entry) != file.read_bytes():
                raise ValueError(f'File contents differ: {path}')
    missing = expected.keys() - seen
    if missing:
        raise ValueError('Missing static files in JAR: ' + ', '.join(sorted(missing)))
    return len(seen)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--jar', type=Path, default=ROOT / 'backend/target/cinematch-2.0.0-SNAPSHOT.jar')
    parser.add_argument('--dist', type=Path, default=ROOT / 'frontend/dist')
    args = parser.parse_args()
    try:
        print(f'Verified {verify(args.jar, args.dist)} packaged static files')
    except (OSError, ValueError, BadZipFile) as error:
        parser.exit(1, f'Web bundle verification failed: {error}\n')
