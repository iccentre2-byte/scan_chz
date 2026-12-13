from pathlib import Path
import tempfile
import unittest
import uuid

from test_core import job, cis, SET_GTIN, A, Store, ValidationError
from catalog import Catalog, PAGE_SIZE, SNAPSHOT_PAGE_SIZE


class CatalogTests(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.store = Store(Path(self.directory.name) / 'queue.sqlite3')
        self.catalog = Catalog(self.store)
        self.device = str(uuid.uuid4())

    def publish(self, items, snapshot=None, part=0, last=True, device=None, label='ТСД 1'):
        return self.catalog.publish(dict(device=device or self.device, label=label, snapshot=snapshot or str(uuid.uuid4()),
                                         part=part, last=last, items=items))

    def test_combines_devices_and_pc_without_adding_to_signing_queue(self):
        uploaded = job()
        self.store.enqueue(uploaded)
        self.store.change(uploaded['id'], 'VERIFIED', document_id='test-doc')
        local = dict(job(), status='COLLECTING', setCode=cis(SET_GTIN, 100), children=[cis(A, 100)])
        self.publish([dict(uploaded, status='LOCAL_READY')])
        self.publish([local], device=str(uuid.uuid4()), label='iPhone')
        page = self.catalog.read({'codes': [uploaded['children'][0] + '\x1d91xxx', local['children'][0][18:]]})
        rows = {row['id']: row for row in page['items']}
        self.assertEqual(len(rows), 2)
        self.assertEqual(rows[uploaded['id']]['sources'], ['ПК', 'ТСД 1'])
        self.assertEqual(rows[uploaded['id']]['status'], 'VERIFIED')
        self.assertEqual(rows[uploaded['id']]['documentId'], 'test-doc')
        self.assertEqual(rows[local['id']]['matchedCodes'], [local['children'][0][18:]])
        self.assertEqual([entry['id'] for entry in self.store.all()], [uploaded['id']])

    def test_partial_snapshot_is_invisible_and_complete_replaces_it_atomically(self):
        old, first, second = [dict(job(), status='LOCAL_READY') for _ in range(3)]
        self.publish([old])
        token = str(uuid.uuid4())
        self.publish([first], token, last=False)
        with self.assertRaises(ValidationError):
            self.publish([second], token, part=2)
        self.assertEqual([row['id'] for row in self.catalog.read({})['items']], [old['id']])
        self.publish([second], token, part=1)
        self.assertEqual({row['id'] for row in self.catalog.read({})['items']}, {first['id'], second['id']})
        self.publish([])
        self.assertEqual(self.catalog.read({})['items'], [])

    def test_cursor_returns_every_set(self):
        records = [dict(job(), status='LOCAL_READY') for _ in range(PAGE_SIZE + 3)]
        self.publish(records)
        page = self.catalog.read({})
        second = self.catalog.read({'cursor': page['cursor']})
        self.assertIsNone(second['cursor'])
        actual = [row['id'] for row in page['items'] + second['items']]
        self.assertEqual(actual, sorted(row['id'] for row in records))

    def test_full_snapshot_rejects_mixed_revisions_and_recovers(self):
        entries = [dict(job(), status='LOCAL_READY') for _ in range(SNAPSHOT_PAGE_SIZE + 3)]
        self.publish(entries)
        first = self.catalog.read({'snapshot': True})
        self.assertEqual(first['total'], len(entries))
        self.assertEqual(first['devices'][0]['count'], len(entries))
        self.publish(entries)
        unchanged = self.catalog.read({'snapshot': True, 'knownRevision': first['revision']})
        self.assertTrue(unchanged['unchanged'])
        received = job()
        self.store.enqueue(received)
        interrupted = self.catalog.read({'snapshot': True, 'cursor': first['cursor'], 'revision': first['revision']})
        self.assertTrue(interrupted['changed'])
        current = self.catalog.read({'snapshot': True})
        page = self.catalog.read({'snapshot': True, 'cursor': current['cursor'], 'revision': current['revision']})
        self.assertEqual(current['total'], len(current['items'] + page['items']))
        self.assertIsNone(page['cursor'])
        self.store.change(received['id'], 'VERIFIED', document_id='verified-doc')
        self.assertNotEqual(self.catalog.read({'snapshot': True})['revision'], current['revision'])
