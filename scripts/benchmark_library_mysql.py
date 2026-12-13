"""Compare personal library reads on trusted JARs using fresh, loopback-only MySQL instances."""
import argparse
import json
from contextlib import ExitStack, closing, contextmanager
from http.client import HTTPConnection
from itertools import product
from pathlib import Path
from time import monotonic, perf_counter_ns, sleep
from urllib.parse import urlencode

from benchmark_catalog import DEFAULT_JAR, launch_app, summary
from benchmark_observation import authenticate, request
from benchmark_observation_mysql import counters, mysql, seed_large_history


def cases():
    for tab, sort, page, search in product(
        ('ALL', 'RATED', 'WATCHED', 'WATCHLIST'), ('recent', 'title', 'rating'),
        (1, 2, 10000), ('', 'film 1')
    ):
        yield 'page?' + urlencode(dict(tab=tab, sort=sort, page=page, size=6, q=search))


@contextmanager
def instance(home, jar, prepared, prefix):
    with mysql(home, prepared=prepared) as (sql, env), launch_app(jar, env) as port, \
            closing(HTTPConnection('127.0.0.1', port, timeout=20)) as client:
        account = authenticate(port)

        def read(path):
            return request(client, account, prefix + path)

        yield sql, read


def seed(sql, size):
    if size == 'short':
        sql("""
            INSERT INTO library_entries(user_id,movie_id,status)
            SELECT u.id,m.id,IF(MOD(m.id,2)=0,'WATCHLIST','WATCHED')
            FROM users u CROSS JOIN movies m WHERE m.id BETWEEN 1 AND 18;
            INSERT INTO reviews(user_id,movie_id,stars,body)
            SELECT u.id,m.id,1+MOD(m.id,5),'test' FROM users u CROSS JOIN movies m
            WHERE m.id BETWEEN 12 AND 24;
        """)
    else:
        sql('DELETE FROM reviews; DELETE FROM library_entries;')
        seed_large_history(sql, 'mixed')


def seed_collections(sql, size):
    shelves, films = (1, 18) if size == 'short' else (50, 500)
    sql(f"""
        DELETE FROM movie_collections;
        INSERT INTO movie_collections(id,user_id,name,description,cover_movie_id,updated_at)
        SELECT CONCAT('shelf-',m.id),u.id,CONCAT('Shelf ',m.id),'Test',IF(MOD(m.id,2)=0,2,NULL),
               '2026-01-01 12:00:00'
          FROM users u CROSS JOIN (SELECT id FROM movies ORDER BY id LIMIT {shelves}) m;
        INSERT INTO collection_movies(collection_id,movie_id,position,note)
        SELECT c.id,m.id,m.id,CONCAT('Note ',m.id)
          FROM movie_collections c CROSS JOIN (SELECT id FROM movies ORDER BY id LIMIT {films}) m;
    """)
    if int(sql('SELECT COUNT(*) FROM collection_movies')) != shelves * films:
        raise ValueError('Unexpected shelf fixture size')


def seed_feedback(sql, size):
    count = {'empty': 0, 'short': 18, 'large': 500}[size]
    sql(f"""
        DELETE FROM recommendation_feedback;
        INSERT INTO recommendation_feedback(user_id,movie_id)
        SELECT u.id,m.id FROM users u CROSS JOIN movies m ORDER BY m.id LIMIT {count};
    """)
    if int(sql('SELECT COUNT(*) FROM recommendation_feedback')) != count:
        raise ValueError('Unexpected feedback fixture size')


def previous_view(read, picker):
    # The previous UI downloaded all metadata but consumed only the ordered id/name pairs.
    def project(_):
        if picker:
            return [{'id': row['id'], 'name': row['name']} for row in read('collections')]
        movies = read('feedback')
        return dict(items=[{'id': m['id'], 'title': m['title']} for m in movies[:5]],
                    total=len(movies), page=1, size=5)
    return project


def seed_reviews(sql, size):
    count = {'empty': 0, 'short': 20, 'large': 3000}[size]
    if count:
        # The test database has one signed-in reader. Only replace the synthetic authors.
        sql(f"""
            DELETE FROM users WHERE username LIKE 'review-%';
            INSERT INTO users(username,display_name,password_hash)
            SELECT CONCAT('review-',a.id,'-',b.id),CONCAT('Test',a.id,'-',b.id),'fixture'
              FROM movies a CROSS JOIN movies b ORDER BY a.id,b.id LIMIT {count};
            INSERT INTO reviews(user_id,movie_id,stars,body,updated_at)
            SELECT id,1,4,IF(MOD(id,5)=0,'',RPAD(username,200,'a')),
                   TIMESTAMPADD(SECOND,id,'2026-01-01 00:00:00')
              FROM users WHERE username LIKE 'review-%';
        """)
    if int(sql("SELECT COUNT(*) FROM reviews WHERE movie_id=1 AND body<>''")) != count * 4 // 5:
        raise ValueError('Unexpected written review count')


def refresh_candidates(sql, read):
    # The short-history phase filled the application's five-minute candidate cache.
    # Direct SQL seeding must publish the catalog change before timing the larger pool.
    sql('UPDATE catalog_revision SET revision=revision+1 WHERE id=1')
    deadline = monotonic() + 15
    while monotonic() < deadline:
        movies = read('me/recommendations/starters')
        if len(movies) == 12 and all(movie['id'] >= 10001 for movie in movies):
            return
        sleep(.25)
    raise TimeoutError('Starter picks still use the old catalog after seeding')


def compare(args, versions, reference):
    # Each version owns its database and counters. Alternate request order so a
    # change in host load during one path affects both builds at similar times.
    sizes = ('short', 'large')
    initialize = seed
    if args.picker:
        initialize = seed_collections
        prefix = '/me/'
        paths = checks = ('collections/choices',)
    elif args.feedback:
        sizes = ('empty', *sizes)
        initialize = seed_feedback
        prefix = '/me/'
        paths = checks = ('feedback/page',)
    elif args.reviews:
        sizes = ('empty', *sizes)
        initialize = seed_reviews
        prefix = '/movies/'
        paths = checks = ('1/reviews',)
    elif args.collections:
        initialize = seed_collections
        prefix = '/me/'
        paths = ('collections', 'collections/shelf-1', 'collections/shelf-1?page=2',
                 'collections/shelf-1?page=10000')
        checks = paths
    elif args.recommendations:
        prefix = '/'
        paths = ('me/recommendation-settings', 'recommendations/status', 'me/recommendations/starters')
        checks = paths
    else:
        prefix = '/me/library/'
        paths = ('state', 'summary', 'page', 'page?tab=RATED&size=6',
                 'page?sort=rating', 'page?sort=title&q=1', 'page?tab=WATCHED&page=2&size=6',
                 'page?tab=RATED&page=10000&size=6', 'page?sort=title&q=1&page=10000')
        checks = (*paths, *cases())
    with ExitStack() as stack:
        clients = {label: stack.enter_context(instance(
            args.mysql_home, jar, args.prepare_current and label == 'current', prefix))
            for label, jar in versions}
        labels = list(clients)
        for size in sizes:
            for sql, _ in clients.values():
                initialize(sql, size)
            readers = {}
            for label, (sql, read) in clients.items():
                if args.picker or args.feedback:
                    previous = 'collections' if args.picker else 'feedback'
                    source = read(previous if label == 'before' else paths[0])
                    payload = json.dumps(source, ensure_ascii=False, separators=(',', ':')).encode()
                    print(label, size, 'JSON bytes', len(payload))
                    if label == 'before':
                        read = previous_view(read, args.picker)
                readers[label] = read
                if size == 'large' and args.recommendations:
                    refresh_candidates(sql, read)
                for path in checks:
                    actual = read(path)
                    if path == 'state':
                        payload = json.dumps(actual, ensure_ascii=False, separators=(',', ':')).encode()
                        print(label, size, 'state entries', len(actual['entries']),
                              'reviews', len(actual['reviews']), 'JSON bytes', len(payload))
                    if args.reviews and len(actual) != {'empty': 0, 'short': 16, 'large': 20}[size]:
                        raise ValueError(f'Unexpected public review response size on {size}')
                    if reference.setdefault((size, path), actual) != actual:
                        raise ValueError(f'Response mismatch on {size} {path}')
            for path in paths:
                for _ in range(10):
                    for read in readers.values():
                        read(path)
                before = {label: counters(sql)['Com_select'] for label, (sql, _) in clients.items()}
                elapsed = {label: [] for label in labels}
                for turn in range(args.repeat):
                    for label in (labels if turn % 2 == 0 else reversed(labels)):
                        read = readers[label]
                        start = perf_counter_ns()
                        actual = read(path)
                        elapsed[label].append((perf_counter_ns() - start) / 1e6)
                        if actual != reference[size, path]:
                            raise ValueError(f'Unstable response on {label} {size} {path}')
                for label, (sql, _) in clients.items():
                    queries = (counters(sql)['Com_select'] - before[label]) / args.repeat
                    print(label, size, path, round(queries, 2), summary(elapsed[label]), flush=True)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--mysql-home', type=Path, required=True)
    parser.add_argument('--baseline', type=Path, required=True)
    parser.add_argument('--jar', type=Path, default=DEFAULT_JAR)
    parser.add_argument('--repeat', type=int, default=60)
    parser.add_argument('--rounds', type=int, default=2)
    parser.add_argument('--paired', action='store_true',
                        help='Run two disposable servers and alternate the builds on each request')
    parser.add_argument('--prepare-current', action='store_true',
                        help='Use cached server prepared statements on the current build only')
    scenario = parser.add_mutually_exclusive_group()
    scenario.add_argument('--recommendations', action='store_true',
                          help='Measure tracking settings, recommendation status and starter picks')
    scenario.add_argument('--collections', action='store_true',
                          help='Measure private collection lists, details and out-of-range pages')
    scenario.add_argument('--picker', action='store_true',
                          help='Compare full collection summaries with the id/name picker endpoint')
    scenario.add_argument('--feedback', action='store_true',
                          help='Compare hidden movie lists with 0, 18 and 500 entries')
    scenario.add_argument('--reviews', action='store_true',
                          help='Read public reviews for films with 0, 20 and 3000 ratings')
    args = parser.parse_args()
    if min(args.repeat, args.rounds) < 1:
        parser.error('repeat and rounds must be positive')
    reference = {}
    versions = [('before', args.baseline), ('current', args.jar)]
    for _ in range(args.rounds):
        if args.paired:
            compare(args, versions, reference)
        else:
            for version in versions:
                compare(args, [version], reference)
        versions.reverse()
    print('Matched responses:', len(reference))
