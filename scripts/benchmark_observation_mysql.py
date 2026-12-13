"""Time authenticated recommendation traffic on a fresh local MySQL, never an existing server."""
import argparse
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack, closing, contextmanager
from hashlib import sha256
from http.client import HTTPConnection
import json
from pathlib import Path
from secrets import token_hex
import socket
import subprocess
import tempfile
import threading
import time
from uuid import UUID

from benchmark_catalog import DEFAULT_JAR, launch_app, summary
from benchmark_observation import authenticate, request


def jdbc_url(port, prepared):
    url = f'jdbc:mysql://127.0.0.1:{port}/bench?characterEncoding=utf8&connectionTimeZone=UTC'
    if prepared:
        url += '&cachePrepStmts=true&useServerPrepStmts=true&prepStmtCacheSize=64&prepStmtCacheSqlLimit=2048'
    return url


@contextmanager
def mysql(home, *, prepared=False):
    """Initialize a private data directory, socket, credentials and loopback port for one JAR."""
    home = home.resolve(strict=True)
    with tempfile.TemporaryDirectory(prefix='cm-bench-') as directory:
        root = Path(directory).resolve()
        with socket.socket() as probe:
            probe.bind(('127.0.0.1', 0))
            port = probe.getsockname()[1]
        password, admin = token_hex(24), token_hex(24)
        setup = root / 'setup.sql'
        setup.write_text(f"""ALTER USER 'root'@'localhost' IDENTIFIED BY '{admin}';
CREATE DATABASE bench CHARACTER SET utf8mb4;
CREATE USER 'bench'@'127.0.0.1' IDENTIFIED BY '{password}';
GRANT ALL ON bench.* TO 'bench'@'127.0.0.1';
""")
        client = root / 'client.cnf'
        client.write_text(f'[client]\nuser=root\npassword={admin}\n')
        sock = root / 'mysql.sock'
        command = [home / 'bin/mysqld', '--no-defaults', f'--basedir={home}',
                   f'--datadir={root}/data', f'--tmpdir={root}', '--mysqlx=OFF',
                   '--secure-file-priv=NULL', '--skip-log-bin', f'--log-error={root}/server.log']
        subprocess.run([*command, '--initialize', '--skip-networking'], cwd=root, check=True, timeout=60)
        process = subprocess.Popen([*command, '--bind-address=127.0.0.1', f'--port={port}',
                                    '--skip-name-resolve', f'--socket={sock}', f'--init-file={setup}',
                                    f'--pid-file={root}/server.pid'], cwd=root)

        def sql(statement):
            return subprocess.check_output(
                [home / 'bin/mysql', f'--defaults-file={client}', '--no-login-paths',
                 '--protocol=SOCKET', f'--socket={sock}', '-BN', 'bench', '-e', statement],
                cwd=root, stderr=subprocess.PIPE, timeout=15, text=True).strip()

        try:
            for _ in range(200):
                if process.poll() is not None:
                    raise RuntimeError('Temporary mysqld stopped before startup')
                if sock.exists():
                    try:
                        datadir, host, actual = sql('SELECT @@datadir,@@bind_address,@@port').split('\t')
                    except subprocess.CalledProcessError:
                        pass
                    else:
                        if Path(datadir) != root / 'data' or host != '127.0.0.1' or int(actual) != port:
                            raise RuntimeError('Unexpected database instance')
                        break
                time.sleep(.1)
            else:
                raise TimeoutError('Temporary mysqld startup')
            yield sql, dict(DATABASE_URL=jdbc_url(port, prepared),
                            DATABASE_USERNAME='bench', DATABASE_PASSWORD=password, SESSION_JDBC_ENABLED='true')
        finally:
            process.terminate()
            try:
                process.wait(timeout=20)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()


def seed(sql, movies):
    # Give each synthetic account 200 historical requests returning the same twelve popular films.
    ids = ','.join(str(int(movie)) for movie in movies)
    sql(f"""
        INSERT INTO recommendation_runs(id,user_id,algorithm_version,mode,segment,created_at)
        SELECT UUID(),u.id,'bench','balanced','new',CURRENT_TIMESTAMP - INTERVAL 1 DAY
        FROM users u CROSS JOIN (SELECT id FROM movies LIMIT 200) sample;
        INSERT INTO recommendation_observations(run_id,movie_id,position)
        SELECT r.id,m.id,FIELD(m.id,{ids}) FROM recommendation_runs r CROSS JOIN movies m
        WHERE m.id IN ({ids}) AND r.algorithm_version='bench';
    """)


def counters(sql):
    return {name: int(value) for name, value in (row.split() for row in sql(
        "SHOW GLOBAL STATUS WHERE Variable_name IN ('Innodb_row_lock_waits','Innodb_row_lock_time',"
        "'Com_select','Com_commit','Com_set_option','Threads_connected','Bytes_sent')"
    ).splitlines())}


def check_exposures(sql, confirmed, expected, has_owner):
    """Verify retained writes after timing. Older runs can be evicted by the 200-run cap."""
    ids = ','.join(str(int(movie)) for movie in expected[:6])
    # The V15 baseline has exposure_order but no per-card owner until V17.
    owner = 'AND o.exposure_user_id=r.user_id' if has_owner else ''
    rows = sql(f"""
        SELECT r.id, COUNT(o.exposed_at),
               SUM(CASE WHEN o.movie_id IN ({ids}) AND o.exposed_at IS NOT NULL
                         {owner} AND o.exposure_order>0 THEN 1 ELSE 0 END)
          FROM recommendation_runs r JOIN recommendation_observations o ON o.run_id=r.id
         GROUP BY r.id
    """)
    checked = 0
    for row in rows.splitlines():
        run, exposed, correct = row.split('\t')
        if run in confirmed:
            if exposed != '6' or correct != '6':
                raise ValueError('Incomplete or misattributed batch exposure')
            checked += 1
    if confirmed and not checked:
        raise ValueError('No confirmed batch retained')
    if sql("""SELECT 1 FROM recommendation_observations o JOIN recommendation_runs r ON r.id=o.run_id
              WHERE o.exposed_at IS NOT NULL GROUP BY r.user_id, o.movie_id, o.exposure_order
              HAVING COUNT(*)>1 LIMIT 1"""):
        raise ValueError('Duplicate per-user movie exposure order')
    return checked


def run_phase(sql, clients, accounts, repeat, expose, expected, has_owner):
    barrier = threading.Barrier(len(clients) + 1)

    def load(index):
        headers = accounts[index % len(accounts)]
        conn = clients[index]
        pages, batches, missing, confirmed = [], [], [], []
        barrier.wait(timeout=10)
        for _ in range(repeat):
            start = time.perf_counter_ns()
            picks = request(conn, headers, '/recommendations/page')['picks']
            pages.append((time.perf_counter_ns() - start) / 1e6)
            run = picks[0]['requestId']
            if not run or any(p['requestId'] != run for p in picks) or [p['movie']['id'] for p in picks] != expected:
                raise ValueError('Inconsistent recommendation')
            if expose:
                start = time.perf_counter_ns()
                response = request(conn, headers, '/me/recommendation-exposures',
                                   dict(requestId=run, movieIds=expected[:6]), allow_missing=True)
                if response is None:
                    missing.append(str(UUID(run)))
                else:
                    batches.append((time.perf_counter_ns() - start) / 1e6)
                    confirmed.append(run)
        return pages, batches, missing, confirmed

    with ThreadPoolExecutor(max_workers=len(clients)) as pool:
        tasks = [pool.submit(load, i) for i in range(len(clients))]
        before = counters(sql)
        start = time.monotonic()
        barrier.wait(timeout=10)
        results = [t.result() for t in tasks]
        elapsed = time.monotonic() - start
        after = counters(sql)
    pages, events, missing, confirmed = [], [], [], set()
    for timings, batches, rejected, runs in results:
        pages.extend(timings)
        events.extend(batches)
        missing.extend(rejected)
        confirmed.update(runs)
    if missing:
        ids = ','.join(f"'{i}'" for i in missing)
        if sql(f'SELECT COUNT(*) FROM recommendation_runs WHERE id IN ({ids})') != '0':
            raise ValueError('Exposure rejected while request still exists')
    result = dict(page=summary(pages), pages_per_sec=round(len(pages) / elapsed, 1),
                  waits=after['Innodb_row_lock_waits'] - before['Innodb_row_lock_waits'],
                  wait_ms=after['Innodb_row_lock_time'] - before['Innodb_row_lock_time'],
                  connections=after['Threads_connected'] - 1,
                  per_page={key: round((after[key] - before[key]) / len(pages), 2)
                            for key in ('Com_select', 'Com_commit', 'Com_set_option', 'Bytes_sent')})
    if expose:
        result['missing'] = len(missing)
        if len(confirmed) != len(events):
            raise ValueError('Reused recommendation ID')
        result['verified_batches'] = check_exposures(sql, confirmed, expected, has_owner)
    if events:
        result['exposures'] = summary(events)
    return result


def seed_large_history(sql, placement):
    """Expand only the disposable catalog. Keep the size of the ranked pool unchanged."""
    missing = 20000 - int(sql('SELECT COUNT(*) FROM movies WHERE listed=TRUE'))
    if missing < 15000 or int(sql('SELECT MAX(id) FROM movies')) >= 10000:
        raise ValueError('Expected the bundled catalog before generating synthetic films')
    sql(f"""
        INSERT INTO movies(id,title,original_title,release_year,genres,runtime,rating,rating_count,
                           director,country,synopsis,poster_url,backdrop_url,featured)
        SELECT 10000+n,CONCAT('Film ',n),'',1970+MOD(n,55),
               ELT(1+MOD(n,7),'剧情,喜剧','科幻,冒险','动画,喜剧','剧情,爱情','悬疑,犯罪','动作,冒险','剧情'),
               80+MOD(n,65),6.5+MOD(n*31,29)/10,10000000-n,
               CONCAT('Director ',MOD(n,1103)),CONCAT('Region ',MOD(n,11)),REPEAT('story ',80),'','',TRUE
          FROM (SELECT ROW_NUMBER() OVER () AS n FROM (SELECT id FROM movies LIMIT 150) a
                CROSS JOIN (SELECT id FROM movies LIMIT 150) b LIMIT {missing}) numbers;
    """)
    second = 20000 if placement == 'mixed' else 10500
    sql(f"""
        INSERT INTO library_entries(user_id,movie_id,status)
        SELECT u.id,m.id,IF(MOD(m.id,4)=0,'WATCHLIST','WATCHED')
          FROM users u CROSS JOIN movies m
         WHERE (m.id BETWEEN 10001 AND 10500 OR m.id BETWEEN {second+1} AND {second+500})
           AND MOD(m.id,4)<>3;
        INSERT INTO reviews(user_id,movie_id,stars)
        SELECT u.id,m.id,1+MOD(m.id,5) FROM users u CROSS JOIN movies m
         WHERE (m.id BETWEEN 10001 AND 10500 OR m.id BETWEEN {second+1} AND {second+500})
           AND MOD(m.id,2)=1;
        INSERT INTO recommendation_feedback(user_id,movie_id)
        SELECT u.id,m.id FROM users u CROSS JOIN movies m WHERE m.id BETWEEN 11501 AND 11525;
    """)
    if sql('SELECT COUNT(*) FROM movies WHERE listed=TRUE') != '20000':
        raise ValueError('Synthetic catalog has the wrong size')
    counts = sql("""
        WITH pool AS (SELECT id FROM movies WHERE listed=TRUE
                      ORDER BY featured DESC,rating_count DESC,id ASC LIMIT 5000),
             history AS (SELECT user_id,movie_id FROM library_entries
                         UNION SELECT user_id,movie_id FROM reviews)
        SELECT COUNT(*),COUNT(pool.id) FROM history LEFT JOIN pool ON pool.id=history.movie_id
        GROUP BY history.user_id
    """)
    expected = 500 if placement == 'mixed' else 1000
    if counts.splitlines() != [f'1000\t{expected}'] * int(sql('SELECT COUNT(*) FROM users')):
        raise ValueError('Unexpected history size or candidate overlap: ' + counts)


def interval_timing(start, end):
    """Estimate interval means from rounded cumulative means. Percentiles cannot be subtracted."""
    count = end['count'] - start['count']
    total = end['avgMs'] * end['count'] - start['avgMs'] * start['count']
    return dict(count=count, avg_ms=round(max(0, total) / count, 3) if count else None)


def queue_metrics(before, after, expected):
    start, end = before['observationWrites'], after['observationWrites']
    result = {key: end[key] - start[key] for key in ('immediate', 'timeouts', 'interruptions')}
    result['queued'] = interval_timing(start['waits'], end['waits'])
    # Timed-out callers are already counted as queued and still attempt the database write.
    if (end['waiting'] or start['waiting'] or result['interruptions']
            or result['queued']['count'] + result['immediate'] != expected):
        raise ValueError('Observation write counters do not match completed requests')
    result['acquisition'] = interval_timing(before['database']['acquisition'], after['database']['acquisition'])
    return result


def benchmark(args, jar, *, prepared=False):
    with ExitStack() as stack:
        sql, environment = stack.enter_context(mysql(args.mysql_home, prepared=prepared))
        if args.pool_size:
            environment['SPRING_DATASOURCE_HIKARI_MAXIMUMPOOLSIZE'] = str(args.pool_size)
        # Use one of the synthetic viewers for out-of-band snapshots. Keep the seed size fixed.
        admin = None
        if args.queue_stats:
            admin = dict(username='bench_' + token_hex(6), password=token_hex(24))
            environment.update(ADMIN_USERNAME=admin['username'], ADMIN_PASSWORD=admin['password'])
        port = stack.enter_context(launch_app(jar, environment))
        accounts = [authenticate(port, existing=admin if i == 0 else None) for i in range(args.clients)]
        clients = [stack.enter_context(closing(HTTPConnection('127.0.0.1', port, timeout=20)))
                   for _ in accounts]
        if args.large_history:
            seed_large_history(sql, args.large_history)
        elif args.history:
            # Identical preferences let us check ranking across clients and versions.
            sql("""
                INSERT INTO reviews(user_id,movie_id,stars)
                    SELECT u.id,m.id,CASE m.id WHEN 1 THEN 5 WHEN 2 THEN 1 ELSE 4 END
                    FROM users u CROSS JOIN movies m WHERE m.id IN (1,2,3);
                INSERT INTO library_entries(user_id,movie_id,status)
                    SELECT u.id,m.id,IF(m.id=4,'WATCHLIST','WATCHED')
                    FROM users u CROSS JOIN movies m WHERE m.id IN (1,2,4);
                INSERT INTO recommendation_feedback(user_id,movie_id) SELECT id,5 FROM users;
            """)
        page = request(clients[0], accounts[0], '/recommendations/page')
        first = page['picks']
        movies = [p['movie']['id'] for p in first]
        if len(set(movies)) != 12:
            raise ValueError('Expected 12 distinct picks')
        sample = UUID(first[0]['requestId'])
        for pick in first:
            if UUID(pick.pop('requestId')) != sample:
                raise ValueError('Different request IDs on one page')
        digest = sha256(json.dumps(page, sort_keys=True).encode()).hexdigest()
        sql(f"DELETE FROM recommendation_runs WHERE id='{sample}'")
        seed(sql, movies)
        has_owner = sql("""SELECT COUNT(*) FROM information_schema.columns
                           WHERE table_schema=DATABASE() AND table_name='recommendation_observations'
                             AND column_name='exposure_user_id'""") == '1'
        result = {'mysql': sql('SELECT VERSION()'), 'movies': movies, 'history': args.history,
                  'exposure_owner_column': has_owner,
                  'large_history': args.large_history,
                  'clients': args.clients, 'pool_size': args.pool_size, 'initial_page': digest}
        for label, users, events in [('shared', accounts[:1], False), ('separate', accounts, False),
                                     ('separate_events', accounts, True), ('shared_events', accounts[:1], True)]:
            warmup = run_phase(sql, clients, users, 15, events, movies, has_owner)
            if args.queue_stats:
                before = request(clients[0], accounts[0], '/admin/performance')
            result[label] = run_phase(sql, clients, users, args.repeat, events, movies, has_owner)
            if args.queue_stats:
                after = request(clients[0], accounts[0], '/admin/performance')
                expected = args.clients * args.repeat * (2 if events else 1)
                result[label]['queue'] = queue_metrics(before, after, expected)
            if events:
                result[label]['warmup_missing'] = warmup['missing']
            counts = sql("""SELECT COUNT(DISTINCT r.id),COUNT(o.movie_id) FROM recommendation_runs r
                            LEFT JOIN recommendation_observations o ON o.run_id=r.id GROUP BY r.user_id""")
            if counts.splitlines() != ['200\t2400'] * args.clients:
                raise ValueError('History invariant failed: ' + counts)
        result['prepared'] = prepared
        result['open_statements'] = int(sql("SHOW GLOBAL STATUS LIKE 'Prepared_stmt_count'").split()[1])
        if args.profile:
            result['statements'] = sql("""SELECT COUNT_STAR,ROUND(AVG_TIMER_WAIT/1e9,3),
                ROUND(SUM_ROWS_EXAMINED/COUNT_STAR),LEFT(DIGEST_TEXT,115)
                FROM performance_schema.events_statements_summary_by_digest WHERE SCHEMA_NAME='bench'
                AND COUNT_STAR>10 ORDER BY SUM_TIMER_WAIT DESC LIMIT 16""").splitlines()
        return result


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--mysql-home', type=Path, required=True)
    parser.add_argument('--jar', type=Path, default=DEFAULT_JAR)
    parser.add_argument('--baseline', type=Path)
    parser.add_argument('--clients', type=int, default=4, choices=range(2, 17))
    parser.add_argument('--repeat', type=int, default=60)
    parser.add_argument('--rounds', type=int, default=1)
    parser.add_argument('--profile', action='store_true')
    parser.add_argument('--prepare-current', action='store_true',
                        help='Use cached server prepared statements on the current build only')
    parser.add_argument('--queue-stats', action='store_true',
                        help='Check observation wait and pool counters on builds with observationWrites')
    history = parser.add_mutually_exclusive_group()
    history.add_argument('--history', action='store_true', help='Seed reviews, watched, watchlist and hidden films')
    history.add_argument('--large-history', choices=['inside', 'mixed'],
                         help='20,000 public films, 1,000 saved or rated, all or half inside the default pool')
    parser.add_argument('--pool-size', type=int, choices=range(1, 33), help='Cap the temporary application connection pool')
    args = parser.parse_args()
    if min(args.repeat, args.rounds) < 1:
        parser.error('repeat and rounds must be positive')
    cases = [('before', args.baseline), ('current', args.jar)] if args.baseline else [('current', args.jar)]
    reference = None
    for turn in range(args.rounds):
        for label, jar in cases:
            data = benchmark(args, jar, prepared=args.prepare_current and label == 'current')
            print(json.dumps(dict(round=turn + 1, version=label, **data)), flush=True)
            if reference is not None and reference != data['initial_page']:
                raise ValueError('Initial recommendation response changed across runs')
            reference = data['initial_page']
            if label == 'current' and any(data[key]['missing'] or data[key]['warmup_missing']
                                          for key in ('shared_events', 'separate_events')):
                raise ValueError('Missing exposure target on the current build')
        cases.reverse()
