import sqlite3
import sys
import tempfile
import unittest
from contextlib import closing
from pathlib import Path
from uuid import uuid4

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'companion_pc'))
from core import ValidationError
from marking_drafts import MarkingDrafts


class MarkingDraftTests(unittest.TestCase):
    short = '010460701074008521TESTSERIAL001'
    compact = short + '\x1d93A+/='
    extended = short[:-1] + '2\x1d91ABCD\x1d92' + ('test+/AB' * 5) + 'xy=='

    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.path = Path(temp.name) / 'marking-drafts.sqlite3'
        self.store = MarkingDrafts(self.path)
        self.batch = {'id': str(uuid4()), 'inn': '7707083893', 'environment': 'production',
                      'codes': [self.compact, self.extended]}

    def test_durable_retry_preserves_both_tail_formats_and_does_not_revive_cleared_data(self):
        ident = self.batch['id']
        receipt = {'id': ident, 'count': 2, 'cleared': False}
        self.assertEqual(self.store.receive(self.batch), receipt)
        self.store = MarkingDrafts(self.path)
        self.assertEqual(self.store.receive(self.batch), receipt)
        self.assertEqual(len(self.store.active()), 1)
        self.assertNotIn('codes', self.store.active()[0])
        self.assertEqual(self.store.export(ident), [self.compact, self.extended])
        self.store.clear(ident)
        self.assertEqual(self.store.active(), [])
        self.assertEqual(self.store.receive(self.batch), dict(receipt, cleared=True))
        with self.assertRaises(ValidationError):
            self.store.export(ident)
        with closing(sqlite3.connect(self.path)) as db:
            self.assertIsNone(db.execute('SELECT codes FROM drafts').fetchone()[0])

    def test_invalid_partial_and_conflicting_batches_are_rejected(self):
        for invalid in [self.short, self.compact.replace('\x1d', ''), self.extended[:-1], self.compact + '\n']:
            with self.subTest(invalid=repr(invalid)), self.assertRaises(ValidationError):
                self.store.receive(dict(self.batch, codes=[invalid]))
        with self.assertRaises(ValidationError):
            self.store.receive(dict(self.batch, codes=[self.compact, self.compact]))
        self.assertEqual(self.store.active(), [])
        self.store.receive(self.batch)
        with self.assertRaises(ValidationError):
            self.store.receive(dict(self.batch, codes=[self.compact]))
        self.assertEqual(self.store.export(self.batch['id']), self.batch['codes'])
