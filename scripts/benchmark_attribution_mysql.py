"""Compare library writes and exposure attribution on two fresh loopback-only MySQL servers."""
import argparse
from contextlib import ExitStack, closing, contextmanager
from http.client import HTTPConnection
import json
from pathlib import Path
from time import perf_counter_ns

from benchmark_catalog import DEFAULT_JAR, launch_app, summary
from benchmark_observation import authenticate
from benchmark_observation_mysql import mysql, seed


@contextmanager
def instance(home, jar):
    with mysql(home) as (sql, env), launch_app(jar, env) as port, \
            closing(HTTPConnection('127.0.0.1', port, timeout=20)) as client:
        headers = authenticate(port)
        owner = int(sql('SELECT id FROM users'))
        sql("""INSERT INTO users(username,display_name,password_hash)
               SELECT CONCAT('viewer_',id),'viewer','unused' FROM movies LIMIT 39""")
        seed(sql, list(range(1, 13)))
        # All viewers see the same popular titles. Ten runs per viewer have first
        # exposures for movies 1..6, with equal timestamps but distinct view order.
        sql("""UPDATE recommendation_observations o JOIN
                   (SELECT id,user_id,ROW_NUMBER() OVER(PARTITION BY user_id ORDER BY id) n
                      FROM recommendation_runs) r ON r.id=o.run_id
                  SET o.exposed_at=CURRENT_TIMESTAMP,o.exposure_user_id=r.user_id,o.exposure_order=r.n
                WHERE MOD(r.n,20)=0 AND o.movie_id<=6""")
        sql('ANALYZE TABLE recommendation_runs,recommendation_observations')

        def write(path, payload):
            start = perf_counter_ns()
            client.request('PUT', '/api/me/' + path, payload, headers)
            response = client.getresponse()
            response.read()
            if response.status != 200:
                raise RuntimeError(f'{path}: HTTP {response.status}')
            return (perf_counter_ns() - start) / 1e6

        yield sql, owner, write


def verify(sql, owner):
    rows = sql("""SELECT r.user_id,o.movie_id,o.exposure_order,o.saved_at IS NOT NULL,o.rating_stars
                    FROM recommendation_observations o JOIN recommendation_runs r ON r.id=o.run_id
                   WHERE o.saved_at IS NOT NULL OR o.rated_at IS NOT NULL ORDER BY o.movie_id""")
    # Only movie 2 was rated. Its automatic watched state is not a save.
    expected = [f"{owner}\t{i}\t200\t{int(i != 2)}\t{'5' if i == 2 else 'NULL'}" for i in range(1, 7)]
    if rows.splitlines() != expected:
        raise ValueError('Unexpected owner, movie, exposure order or attributed action')


def compare(args, versions):
    with ExitStack() as stack:
        clients = {label: stack.enter_context(instance(args.mysql_home, jar)) for label, jar in versions}
        labels = list(clients)
        for path, data in [('library/1', dict(status='WATCHLIST')), ('reviews/2', dict(stars=5, body='test')),
                           ('library/batch', dict(action='WATCHLIST', movieIds=list(range(3, 13))))]:
            payload = json.dumps(data)
            samples = {label: [] for label in labels}
            for turn in range(-10, args.repeat):
                for label in (labels if turn % 2 == 0 else reversed(labels)):
                    elapsed = clients[label][2](path, payload)
                    if turn >= 0:
                        samples[label].append(elapsed)
            for label in labels:
                print(label, path, summary(samples[label]), flush=True)
        for label, (sql, owner, _) in clients.items():
            verify(sql, owner)
            statements = sql("""SELECT COUNT_STAR,ROUND(AVG_TIMER_WAIT/1e9,3),
                                 ROUND(SUM_ROWS_EXAMINED/COUNT_STAR),LEFT(DIGEST_TEXT,100)
                            FROM performance_schema.events_statements_summary_by_digest
                           WHERE SCHEMA_NAME='bench' AND DIGEST_TEXT LIKE 'SELECT%recommendation_observations%'
                             AND COUNT_STAR>10""")
            print(label, 'verified', statements.splitlines(), flush=True)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--mysql-home', type=Path, required=True)
    parser.add_argument('--baseline', type=Path, required=True)
    parser.add_argument('--jar', type=Path, default=DEFAULT_JAR)
    parser.add_argument('--repeat', type=int, default=100)
    parser.add_argument('--rounds', type=int, default=2)
    args = parser.parse_args()
    if min(args.repeat, args.rounds) < 1:
        parser.error('repeat and rounds must be positive')
    builds = [('before', args.baseline), ('current', args.jar)]
    for _ in range(args.rounds):
        compare(args, builds)
        builds.reverse()
