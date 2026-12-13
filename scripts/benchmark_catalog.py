#!/usr/bin/env python3
"""Compare local CineMatch JARs on a disposable H2 catalog. Requires no running service."""
import argparse
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
import http.client
import json
import math
import os
from pathlib import Path
import socket
import statistics
import subprocess
import tempfile
import threading
import time
from urllib.parse import urlencode

ROOT = Path(__file__).resolve().parents[1]
CATALOG = ROOT / 'data/catalog'
DEFAULT_JAR = ROOT / 'backend/target/cinematch-2.0.0-SNAPSHOT.jar'


def isolated_app(jar):
    """Always launch a separate process on loopback with a fresh in-memory database."""
    return launch_app(jar, {
        'DATABASE_URL': 'jdbc:h2:mem:browse;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1',
        'DATABASE_USERNAME': 'sa', 'DATABASE_PASSWORD': '', 'SESSION_JDBC_ENABLED': 'false',
    })


@contextmanager
def launch_app(jar, database):
    """Run a trusted local build against the benchmark's disposable database."""
    java = Path(os.environ['JAVA_HOME']) / 'bin/java' if 'JAVA_HOME' in os.environ else 'java'
    with tempfile.TemporaryDirectory(prefix='cinematch-browse-') as workspace:
        log = Path(workspace) / 'app.log'
        with socket.socket() as probe:
            probe.bind(('127.0.0.1', 0))
            port = probe.getsockname()[1]
        command = [
            java, '-Xms384m', '-Xmx512m', '-jar', jar.resolve(strict=True),
            '--server.address=127.0.0.1', f'--server.port={port}',
            '--app.recommender.train=',
            f'--app.recommender.data-directory={workspace}/models',
            f'--app.catalog.import-file={CATALOG}/movies.json',
            f'--app.catalog.poster-directory={CATALOG}/posters',
        ]
        if not database.get('ADMIN_USERNAME'):
            command.extend(['--app.admin.username=', '--app.admin.password='])
        with log.open('w') as output:
            env = {key: os.environ[key] for key in ('HOME', 'PATH', 'JAVA_HOME', 'LANG') if key in os.environ}
            process = subprocess.Popen(command, cwd=workspace, env={**env, **database},
                                       stdout=output, stderr=subprocess.STDOUT)
            try:
                deadline = time.monotonic() + 60
                while 'Catalog import complete' not in log.read_text(errors='replace'):
                    if process.poll() is not None or time.monotonic() > deadline:
                        raise RuntimeError('Catalog startup failed.\n' + log.read_text(errors='replace')[-1200:])
                    time.sleep(.1)
                yield port
            finally:
                if process.poll() is None:
                    process.terminate()
                    try:
                        process.wait(timeout=20)
                    except subprocess.TimeoutExpired:
                        process.kill()
                        process.wait()


def movies(**filters):
    return '/api/movies?' + urlencode(filters)


def fetch(client, path):
    start = time.perf_counter_ns()
    client.request('GET', path, headers={'Accept': 'application/json'})
    response = client.getresponse()
    body = response.read()
    ms = (time.perf_counter_ns() - start) / 1_000_000
    if response.status != 200:
        raise RuntimeError(f'{path} returned HTTP {response.status}')
    return ms, body


def summary(samples):
    return {'n': len(samples), 'median_ms': round(statistics.median(samples), 3),
            'p95_ms': round(sorted(samples)[math.ceil(len(samples) * .95) - 1], 3)}


def check(client, reference):
    filters = [
        {}, {'q': '周星驰'}, {'q': 'NOLAN'}, {'q': ' 星 '}, {'q': 'Interstellar'},
        {'q': '%_'}, {'q': '_a_'}, {'q': '不存在004'}, {'genre': '灾难'},
        {'genre': '剧情', 'maxRuntime': 120, 'yearFrom': 1990, 'yearTo': 2020},
        {'q': 'the', 'genre': '剧情', 'yearTo': 2023, 'maxRuntime': 180},
        {'yearFrom': 2019}, {'yearTo': 1999},
    ]
    paths = [movies(**query, sort=sort, page=page, size=size)
             for query in filters for sort in ('popular', 'rating', 'recent')
             for page, size in ((1, 12), (2, 12), (1, 48), (1, 1), (10000, 48))]
    paths += ['/api/movies/featured', '/api/movies/3/related', '/api/movies/12/related']
    results = {}
    for path in paths:
        data = json.loads(fetch(client, path)[1])
        if reference is not None and data != reference[path]:
            raise RuntimeError(f'Response changed for {path}')
        results[path] = data
    if results[paths[0]]['total'] != len(json.loads((CATALOG / 'movies.json').read_bytes())):
        raise RuntimeError('Unexpected number of catalog entries')
    return results


def benchmark(jar, reference=None):
    repeated = [
        movies(), movies(q='周星驰'), movies(q='Interstellar'),
        movies(genre='剧情', maxRuntime=120, yearFrom=1990, yearTo=2020),
        movies(page=3, sort='rating'), movies(sort='recent'), movies(q='不存在004'),
        movies(q='the', page=2),
    ]
    mixed = repeated + ['/api/movies/featured', '/api/movies/1/related']
    with isolated_app(jar) as port:
        def connect():
            return http.client.HTTPConnection('127.0.0.1', port, timeout=15)

        client = connect()
        try:
            for i in range(150):
                fetch(client, mixed[i % len(mixed)])
            for i in range(60):
                fetch(client, movies(q=f'warmup-{i}'))
            for path in repeated:
                fetch(client, path)
            times = {
                'repeated': [fetch(client, path)[0] for _ in range(40) for path in repeated],
                'distinct_misses': [fetch(client, movies(q=f'NoHit-{i:03}'))[0] for i in range(120)],
            }
            barrier = threading.Barrier(8, timeout=30)

            def worker(offset):
                connection = connect()
                try:
                    for path in mixed:
                        fetch(connection, path)
                    barrier.wait()
                    return [fetch(connection, mixed[(i + offset) % len(mixed)])[0] for i in range(100)]
                finally:
                    connection.close()

            with ThreadPoolExecutor(max_workers=8) as pool:
                times['concurrent'] = [v for batch in pool.map(worker, range(8)) for v in batch]
            results = check(client, reference)
        finally:
            client.close()
    return results, {key: summary(values) for key, values in times.items()}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--jar', type=Path, default=DEFAULT_JAR)
    parser.add_argument('--baseline', type=Path, help='Trusted previous local build for exact response comparison')
    args = parser.parse_args()
    reference = None
    report = {}
    if args.baseline:
        reference, report['before'] = benchmark(args.baseline)
    results, report['current'] = benchmark(args.jar, reference)
    report['responses_checked'] = len(results)
    report['compared'] = reference is not None
    print(json.dumps(report, indent=2))


if __name__ == '__main__':
    main()
