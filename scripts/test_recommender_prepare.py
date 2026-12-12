import argparse
import contextlib
import io
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import prepare_recommender as prepare


class PreparationTest(unittest.TestCase):
    def test_normalization_preserves_identity_guards(self):
        self.assertEqual(prepare.normalized('Matrix, The (1999)'), prepare.normalized('The Matrix (1999)'))
        self.assertEqual(prepare.year('Toy Story (1995)'), 1995)
        self.assertNotEqual(prepare.normalized('Toy Story (1995)'), prepare.normalized('Toy Story 2 (1999)'))

    def run_fixture(self, root, linked_title='Toy Story (1995)', catalog_year=1995, duplicate=False):
        source = root / 'source'; links = root / 'links'
        source.mkdir(); links.mkdir()
        (source / 'movies.dat').write_text('1::Toy Story (1995)::Animation\n')
        (source / 'ratings.dat').write_text('1::1::5::100\n')
        (links / 'movies.csv').write_text(f'movieId,title,genres\n1,{linked_title},Animation\n')
        (links / 'links.csv').write_text('movieId,imdbId,tmdbId\n1,0114709,862\n')
        wiki = root / 'wiki.json'; metadata = root / 'catalog.json'
        wiki.write_text(json.dumps([{'douban': {'value': '42'}, 'imdb': {'value': 'tt0114709'}}]))
        metadata.write_text('[]')
        movie = {'id': 700, 'title': '玩具总动员', 'originalTitle': 'Toy Story', 'releaseYear': catalog_year,
                 'sourceId': '42', 'sourceUrl': 'https://movie.douban.com/subject/42/'}
        catalog = [movie, {**movie, 'id': 701}] if duplicate else [movie]
        args = argparse.Namespace(movielens=str(source), links=str(links), wikidata=str(wiki), catalog_metadata=str(metadata),
                                  base_url='http://127.0.0.1:8080', output=str(root / 'output'), name='fixture')
        with patch.object(prepare, 'fetch_catalog', return_value=catalog), contextlib.redirect_stdout(io.StringIO()):
            prepare.prepare(args)
        return json.loads((root / 'output/mappings.json').read_text())

    def test_joins_by_imdb_not_local_numeric_id(self):
        with tempfile.TemporaryDirectory() as directory:
            maps = self.run_fixture(Path(directory))
            self.assertEqual(1, len(maps))
            self.assertEqual((700, 1, 'tt0114709'), (maps[0]['movieId'], maps[0]['itemId'], maps[0]['imdbId']))
            manifest = json.loads((Path(directory) / 'output/manifest.json').read_text())
            self.assertEqual('live', manifest['catalogIdMode'])

    def test_conflicting_title_year_and_duplicates_are_excluded(self):
        for options in [{'linked_title': 'Another Movie (1995)'}, {'catalog_year': 1996}, {'duplicate': True}]:
            with self.subTest(options=options), tempfile.TemporaryDirectory() as directory:
                self.assertEqual([], self.run_fixture(Path(directory), **options))


class OfflineMappingTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.output = self.root / 'result'
        self.args = argparse.Namespace(
            movielens=self.root, links=None, wikidata=self.root / 'wiki.json',
            catalog_metadata=self.root / 'catalog.json', offline_catalog=True,
            base_url=None, output=self.output, name='fixture')
        self.movie = {'title': '玩具总动员', 'originalTitle': 'Toy Story', 'releaseYear': 1995}
        self.metadata = {'sourceId': '42', 'sourceUrl': 'https://movie.douban.com/subject/42/',
                         'movie': self.movie}
        self.wiki = {'douban': {'value': '42'}, 'film': {'value': 'Q1'},
                     'imdb': {'value': 'tt0114709'}, 'tmdb': {'value': '862'}}
        self.args.wikidata.write_text(json.dumps([self.wiki]))
        self.args.catalog_metadata.write_text(json.dumps([self.metadata]))
        (self.root / 'movies.csv').write_text(
            'movieId,title,genres\n7,Toy Story (1995),Animation\n8,Another Movie (2004),Drama\n')
        (self.root / 'ratings.csv').write_text('userId,movieId,rating,timestamp\n1,7,3.5,100\n2,8,5,101\n')
        self.links = 'movieId,imdbId,tmdbId\n7,0114709,862\n'
        (self.root / 'links.csv').write_text(self.links)

    def generate(self):
        with patch.object(prepare, 'fetch_catalog', side_effect=AssertionError('offline mode accessed the API')), \
                contextlib.redirect_stdout(io.StringIO()):
            prepare.prepare(self.args)
        return json.loads((self.output / 'mapping-report.json').read_text())

    def test_csv_uses_synthetic_ids_and_preserves_all_ratings(self):
        unknown = dict(self.metadata, sourceId='77', sourceUrl='https://movie.douban.com/subject/77/')
        self.args.catalog_metadata.write_text(json.dumps([unknown, self.metadata]))
        report = self.generate()
        manifest = json.loads((self.output / 'manifest.json').read_text())
        self.assertEqual('offline', manifest['catalogIdMode'])
        self.assertEqual('offline', report['catalogIdMode'])
        self.assertEqual((2, 1, 1), (manifest['ratings'], manifest['mappedItems'], manifest['mappedRatings']))
        self.assertEqual({'no_wikidata_imdb': 1}, report['summary']['excludedByReason'])
        self.assertEqual({'1-4': 1, '5-9': 0, '10+': 0}, report['summary']['ratingsPerMappedItem'])
        self.assertEqual((2, 7), (report['mapped'][0]['movieId'], report['mapped'][0]['itemId']))
        self.assertEqual(prepare.digest(self.output / 'mappings.json'), manifest['sha256']['mappings.json'])
        self.assertIn('1,7,3.5,100\n', (self.output / 'ratings.csv').read_text())
        with self.assertRaisesRegex(ValueError, '已存在'):
            self.generate()

    def test_tmdb_conflict_and_unrated_identity_have_distinct_reasons(self):
        (self.root / 'links.csv').write_text(self.links.replace('862', '999'))
        self.assertEqual('tmdb_conflict', self.generate()['excluded'][0]['reason'])
        self.args.output = self.output = self.root / 'unrated'
        (self.root / 'links.csv').write_text(self.links)
        (self.root / 'ratings.csv').write_text('userId,movieId,rating,timestamp\n2,8,5,101\n')
        self.assertEqual('no_ratings', self.generate()['excluded'][0]['reason'])

    def test_conflicting_movielens_identifiers_rejected_in_both_directions(self):
        for row in ['7,1234567,862', '8,0114709,862']:
            with self.subTest(row=row):
                self.args.output = self.output = self.root / row
                (self.root / 'links.csv').write_text(self.links + row + '\n')
                self.assertEqual('ambiguous_movielens_link', self.generate()['excluded'][0]['reason'])

    def test_same_imdb_with_conflicting_wikidata_entities_or_sources_is_not_guessed(self):
        for field in ['film', 'douban']:
            with self.subTest(field=field):
                self.args.output = self.output = self.root / field
                other = {**self.wiki, field: {'value': '2'}}
                self.args.wikidata.write_text(json.dumps([self.wiki, other]))
                self.assertEqual('ambiguous_wikidata', self.generate()['excluded'][0]['reason'])

    def test_invalid_rows_leave_no_partial_output(self):
        for path, row in [('movies.csv', '7,Duplicate (2001),Action'),
                          ('ratings.csv', '1,7,4,102'), ('links.csv', '1,not-an-id,123')]:
            with self.subTest(path=path):
                file = self.root / path
                original = file.read_text()
                file.write_text(original + row + '\n')
                with self.assertRaises(ValueError):
                    self.generate()
                self.assertFalse(self.output.exists())
                file.write_text(original)

    def test_bad_source_url_never_falls_back_to_title(self):
        self.args.offline_catalog = False
        changed = dict(self.movie, id=77, sourceId='42', sourceUrl='https://movie.douban.com/subject/43/')
        with patch.object(prepare, 'fetch_catalog', return_value=[changed]), contextlib.redirect_stdout(io.StringIO()):
            prepare.prepare(self.args)
        report = json.loads((self.output / 'mapping-report.json').read_text())
        self.assertEqual('source_url_conflict', report['excluded'][0]['reason'])
        self.assertEqual([], report['mapped'])

    def test_mixed_rating_and_movie_formats_are_rejected(self):
        (self.root / 'ratings.csv').rename(self.root / 'ratings.dat')
        with self.assertRaisesRegex(ValueError, '同一数据包'):
            self.generate()
        self.assertFalse(self.output.exists())

    def test_repeated_site_id_fails_closed(self):
        with patch.object(prepare, 'fetch_catalog', return_value=[{'id': 1}, {'id': 1}]), \
                self.assertRaisesRegex(ValueError, '重复'):
            prepare.catalog_rows([], False, 'fixture')


if __name__ == '__main__':
    unittest.main()
