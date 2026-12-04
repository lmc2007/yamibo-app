"""Exercise RSS chapter-state migration and refresh against production SQLite queries."""
import pathlib
import re
import sqlite3
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[3]
SQL = ROOT / 'shared/src/commonMain/sqldelight/me/thenano/yamibo/yamibo_app'


def query(file, name):
    return re.search(rf'(?m)^{name}:\n([^;]+);', (SQL / file).read_text()).group(1)


class RssChapterStateTest(unittest.TestCase):
    def test_legacy_read_reset_and_refresh(self):
        with sqlite3.connect(':memory:') as db:
            for migration in ('19.sqm', '21.sqm', '24.sqm', '25.sqm'):
                db.executescript((SQL / migration).read_text())
            insert = query('RssSearchSubscriptionResult.sq', 'insertResultIgnore')
            upsert = query('LocalChapterState.sq', 'upsert')
            count = query('RssSearchSubscriptionResult.sq', 'countUnreadBySubscription')
            count_all = query('RssSearchSubscriptionResult.sq', 'countUnreadAll')
            update = query('RssSearchSubscriptionResult.sq', 'updateExistingResult')
            def refresh(tid, read_at=None):
                db.execute(insert, (1, tid, 'title', None, None, 0, 'url', None, None,
                                    None, None, None, None, None, None, None, None,
                                    3, 3, read_at, None, None))
                db.execute(update, ('refreshed title', None, None, 0, 'url', None, None,
                                    None, None, None, None, None, None, None, None,
                                    8, 1, 0, 1, tid))
            refresh(10, 3)
            db.execute(upsert, ('RssSearchThread', 1, 11, 'reset', 0, 0, None, None, 4))
            refresh(11, 3)
            db.executescript((SQL / '49.sqm').read_text())
            self.assertEqual(db.execute(count, (1,)).fetchone()[0], 1)
            db.execute(upsert, ('RssSearchThread', 1, 12, 'read before refresh', 1, 100, None, None, 5))
            refresh(12)
            refresh(12)
            self.assertEqual(db.execute(count, (1,)).fetchone()[0], 1)
            db.execute(upsert, ('RssSearchThread', 1, 12, 'reset', 0, 0, None, None, 6))
            refresh(12)
            self.assertEqual(db.execute(count, (1,)).fetchone()[0], 2)
            db.execute(upsert, ('RssSearchThread', 1, 10, '', -1, 0, None, None, 7))
            refresh(10, 3)
            self.assertEqual(db.execute(count, (1,)).fetchone()[0], 3)
            self.assertEqual(db.execute(count_all).fetchone()[0], 3)
            self.assertIsNone(db.execute(query('LocalChapterState.sq', 'getByTarget'),
                                         ('RssSearchThread', 1, 10)).fetchone())


if __name__ == '__main__':
    unittest.main()
