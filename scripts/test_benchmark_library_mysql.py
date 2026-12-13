import unittest
from unittest.mock import Mock, patch

from benchmark_attribution_mysql import verify
from benchmark_library_mysql import previous_view, refresh_candidates, seed_collections, seed_feedback, seed_reviews


class RecommendationBenchmarkTest(unittest.TestCase):
    def test_picker_compares_every_name_in_order(self):
        source = Mock(return_value=[dict(id='b', name='B', movieCount=7), dict(id='a', name='A')])
        self.assertEqual([dict(id='b', name='B'), dict(id='a', name='A')],
                         previous_view(source, True)('collections/choices'))
        source.assert_called_once_with('collections')

    def test_hidden_view_compares_first_five_titles_and_whole_count(self):
        movies = [dict(id=i, title=str(i), synopsis='text') for i in range(7)]
        self.assertEqual(dict(page=1, size=5, total=7, items=[dict(id=i, title=str(i)) for i in range(5)]),
                         previous_view(lambda _: movies, False)('feedback/page'))
        with self.assertRaises(ValueError):
            seed_feedback(Mock(return_value='18'), 'large')

    def test_collection_benchmark_rejects_incomplete_fixtures(self):
        for size, count in [('short', 18), ('large', 25000)]:
            seed_collections(Mock(return_value=str(count)), size)
            with self.assertRaises(ValueError):
                seed_collections(Mock(return_value=str(count - 1)), size)

    def test_public_review_fixture_excludes_empty_text(self):
        for size, count in [('empty', 0), ('short', 16), ('large', 2400)]:
            seed_reviews(Mock(return_value=str(count)), size)
            with self.assertRaises(ValueError):
                seed_reviews(Mock(return_value=str(count + 1)), size)

    def test_refresh_waits_for_a_full_new_starter_group(self):
        sql = Mock()
        new = [{'id': 10001 + i} for i in range(12)]
        read = Mock(side_effect=[[{'id': 1}] + new[1:], new[:-1], new])
        with patch('benchmark_library_mysql.sleep'):
            refresh_candidates(sql, read)
        sql.assert_called_once()
        self.assertEqual(3, read.call_count)

    def test_refresh_rejects_a_stale_catalog(self):
        with patch('benchmark_library_mysql.monotonic', side_effect=[0, 1, 16]), \
                patch('benchmark_library_mysql.sleep'), self.assertRaises(TimeoutError):
            refresh_candidates(Mock(), lambda _: [{'id': 1}])

    def test_attribution_check_detects_wrong_users_orders_and_actions(self):
        rows = ['1\t1\t200\t1\tNULL', '1\t2\t200\t0\t5']
        rows.extend(f'1\t{i}\t200\t1\tNULL' for i in range(3, 7))
        verify(lambda _: '\n'.join(rows), 1)
        for invalid in ['2\t2\t200\t0\t5', '1\t2\t180\t0\t5', '1\t2\t200\t1\t5']:
            with self.subTest(row=invalid), self.assertRaises(ValueError):
                verify(lambda _: '\n'.join([rows[0], invalid, *rows[2:]]), 1)
