"""Local collection of original label data for outstanding application reports."""
from contextlib import closing
from hashlib import sha256
import json
import re
import sqlite3
import time
from uuid import UUID

from core import HOSTS, ValidationError, dumps, valid_gtin, valid_inn


FULL_CODE = re.compile(r'01[0-9]{14}21[!-~]{13}\x1d(?:93[!-~]{4}|91[!-~]{4}\x1d92[!-~]{44})')


def draft_id(value):
    if not isinstance(value, str):
        raise ValidationError('Неверный номер черновика')
    try:
        return str(UUID(value))
    except ValueError:
        raise ValidationError('Неверный номер черновика') from None


class MarkingDrafts:
    def __init__(self, path):
        self.path = path
        with closing(self.connect()) as db, db:
            db.execute('''CREATE TABLE IF NOT EXISTS drafts (
                id TEXT PRIMARY KEY, inn TEXT NOT NULL, environment TEXT NOT NULL,
                received REAL NOT NULL, count INTEGER NOT NULL, digest TEXT NOT NULL, codes TEXT
            )''')

    def connect(self):
        db = sqlite3.connect(self.path, timeout=10)
        db.row_factory = sqlite3.Row
        db.execute('PRAGMA secure_delete=ON')
        return db

    def receive(self, batch):
        if not isinstance(batch, dict) or set(batch) != {'id', 'inn', 'environment', 'codes'}:
            raise ValidationError('Неверный формат черновика полных кодов')
        ident = draft_id(batch['id'])
        inn, environment, codes = batch['inn'], batch['environment'], batch['codes']
        if not valid_inn(inn) or not isinstance(environment, str) or environment not in HOSTS:
            raise ValidationError('Неверный ИНН или контур черновика')
        if not isinstance(codes, list) or not 1 <= len(codes) <= 1000:
            raise ValidationError('В черновике должно быть от 1 до 1000 полных кодов')
        identities = set()
        for code in codes:
            if not isinstance(code, str) or not FULL_CODE.fullmatch(code) or not valid_gtin(code[2:16]):
                raise ValidationError('Черновик содержит неполный Data Matrix или утраченный разделитель GS')
            identity = code[:31]
            if identity in identities:
                raise ValidationError('В черновике повторяется КИ')
            identities.add(identity)
        digest = sha256(dumps(batch).encode('utf-8')).hexdigest()
        with closing(self.connect()) as db, db:
            db.execute('''INSERT INTO drafts(id,inn,environment,received,count,digest,codes)
                VALUES(?,?,?,?,?,?,?) ON CONFLICT(id) DO NOTHING''',
                (ident, inn, environment, time.time(), len(codes), digest, dumps(codes)))
            row = db.execute('SELECT count,digest,codes IS NULL AS cleared FROM drafts WHERE id=?', (ident,)).fetchone()
            if row['digest'] != digest:
                raise ValidationError('На ПК уже принят черновик с этим номером и другим содержимым')
            return {'id': ident, 'count': row['count'], 'cleared': bool(row['cleared'])}

    def active(self):
        with closing(self.connect()) as db:
            return [dict(row) for row in db.execute(
                'SELECT id,inn,environment,received,count FROM drafts WHERE codes IS NOT NULL ORDER BY received DESC')]

    def export(self, ident):
        with closing(self.connect()) as db:
            row = db.execute('SELECT codes FROM drafts WHERE id=?', (draft_id(ident),)).fetchone()
        if row is None or row['codes'] is None:
            raise ValidationError('Черновик уже удалён или отсутствует')
        return json.loads(row['codes'])

    def clear(self, ident):
        with closing(self.connect()) as db, db:
            db.execute('UPDATE drafts SET codes=NULL WHERE id=?', (draft_id(ident),))
