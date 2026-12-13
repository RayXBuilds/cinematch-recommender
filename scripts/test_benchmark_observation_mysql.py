import sqlite3
import unittest
from urllib.parse import parse_qs, urlsplit

from benchmark_observation_mysql import check_exposures, jdbc_url, queue_metrics


class PreparedStatementsTest(unittest.TestCase):
    def test_only_current_mode_changes_driver_options(self):
        baseline = jdbc_url(40321, False)
        tuned = jdbc_url(40321, True)
        self.assertEqual('jdbc:mysql://127.0.0.1:40321/bench', baseline.split('?')[0])
        self.assertTrue(tuned.startswith(baseline + '&'))
        options = parse_qs(urlsplit(tuned).query)
        self.assertEqual(['true'], options['useServerPrepStmts'])
        self.assertEqual(['true'], options['cachePrepStmts'])
        self.assertEqual(['64'], options['prepStmtCacheSize'])
        self.assertEqual(['2048'], options['prepStmtCacheSqlLimit'])
        self.assertNotIn('PrepStmts', baseline)


class QueueMetricsTest(unittest.TestCase):
    @staticmethod
    def snapshot(immediate, waits, mean, timeouts=0, waiting=0):
        return {
            'observationWrites': dict(immediate=immediate, waits=dict(count=waits, avgMs=mean),
                                      timeouts=timeouts, waiting=waiting, interruptions=0),
            'database': dict(acquisition=dict(count=immediate + waits, avgMs=0.1)),
        }

    def test_subtracts_warmup_and_counts_timeouts_once(self):
        before = self.snapshot(10, 2, 1)
        after = self.snapshot(14, 4, 26, timeouts=1)
        delta = queue_metrics(before, after, 6)
        self.assertEqual({'count': 2, 'avg_ms': 51}, delta['queued'])
        self.assertEqual({'count': 6, 'avg_ms': 0.1}, delta['acquisition'])
        self.assertEqual(1, delta['timeouts'])
        self.assertIsNone(queue_metrics(after, self.snapshot(16, 4, 26, 1), 2)['queued']['avg_ms'])

    def test_rejects_incomplete_counts_or_unfinished_queue(self):
        before = self.snapshot(0, 0, 0)
        for after in [self.snapshot(1, 0, 0), self.snapshot(2, 0, 0, waiting=1)]:
            with self.assertRaisesRegex(ValueError, 'counters'):
                queue_metrics(before, after, 2)


class ExposureCheckTest(unittest.TestCase):
    def setUp(self):
        self.db = sqlite3.connect(':memory:')
        self.addCleanup(self.db.close)
        self.db.executescript("""
            CREATE TABLE recommendation_runs(id TEXT, user_id INTEGER);
            CREATE TABLE recommendation_observations(
                run_id TEXT, movie_id INTEGER, exposed_at INTEGER,
                exposure_user_id INTEGER, exposure_order INTEGER,
                PRIMARY KEY(run_id,movie_id));
            INSERT INTO recommendation_runs VALUES ('current',1),('other',2);
        """)
        self.db.executemany('INSERT INTO recommendation_observations VALUES (?,?,?,?,?)', [
            (run, movie, 1 if movie <= 6 else None, user if movie <= 6 else None, 1 if movie <= 6 else 0)
            for run, user in [('current', 1), ('other', 2)] for movie in range(1, 13)
        ])

    def sql(self, query):
        return '\n'.join('\t'.join(map(str, row)) for row in self.db.execute(query))

    def test_only_confirmed_retained_batches_are_counted(self):
        self.assertEqual(1, check_exposures(self.sql, {'current', 'evicted'}, list(range(1, 13)), True))
        with self.assertRaisesRegex(ValueError, 'No confirmed'):
            check_exposures(self.sql, {'evicted'}, list(range(1, 13)), True)

    def test_rejects_missing_extra_wrong_movie_or_owner(self):
        for change in ['exposed_at=NULL', 'exposure_user_id=3', 'movie_id=13', 'exposure_order=0']:
            with self.subTest(change=change):
                self.db.execute('SAVEPOINT change')
                self.db.execute(f"UPDATE recommendation_observations SET {change} WHERE movie_id=1")
                with self.assertRaisesRegex(ValueError, 'Incomplete'):
                    check_exposures(self.sql, {'current'}, list(range(1, 13)), True)
                self.db.execute('ROLLBACK TO change')
        self.db.execute('UPDATE recommendation_observations SET exposed_at=1 WHERE movie_id=7')
        with self.assertRaisesRegex(ValueError, 'Incomplete'):
            check_exposures(self.sql, {'current'}, list(range(1, 13)), True)

    def test_legacy_schema_uses_owner_from_parent_run(self):
        self.db.execute("ALTER TABLE recommendation_observations RENAME TO cards")
        self.db.execute("""CREATE VIEW recommendation_observations AS
            SELECT run_id, movie_id, exposed_at, exposure_order FROM cards""")
        self.assertEqual(1, check_exposures(self.sql, {'current'}, list(range(1, 13)), False))

    def test_duplicate_order_is_scoped_to_user_and_film(self):
        self.db.execute("INSERT INTO recommendation_runs VALUES ('earlier',1)")
        self.db.execute("INSERT INTO recommendation_observations VALUES ('earlier',1,1,1,1)")
        with self.assertRaisesRegex(ValueError, 'Duplicate'):
            check_exposures(self.sql, {'current'}, list(range(1, 13)), True)
