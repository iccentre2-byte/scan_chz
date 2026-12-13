"""Search copies from collectors and PC jobs in the helper's existing database."""
import json
import re
import time
import uuid

from core import HOSTS, STATES, STATUS_RU, ValidationError, dumps, normalize_code, valid_inn


PAGE_SIZE = 25
PUBLISH_SIZE = 200
LOCAL_STATUS = {'COLLECTING': 'Набор собирается', 'LOCAL_READY': 'Собран на устройстве'}


def uid(value):
    if not isinstance(value, str):
        raise ValidationError('Нужен идентификатор общей базы')
    return str(uuid.UUID(value))


def item(value):
    if not isinstance(value, dict):
        raise ValidationError('Неверная запись общей базы')
    environment, inn, status = (value.get(key) for key in ('environment', 'inn', 'status'))
    children = value.get('children')
    document = value.get('documentId')
    if not isinstance(environment, str) or environment not in HOSTS or not valid_inn(inn):
        raise ValidationError('Проверьте ИНН и контур записи общей базы')
    if not isinstance(status, str) or status not in STATES | LOCAL_STATUS.keys():
        raise ValidationError('Неизвестный статус записи общей базы')
    if not isinstance(children, list) or len(children) > 1000 or (not children and status != 'COLLECTING'):
        raise ValidationError('Неверный состав записи общей базы')
    if document is not None and (not isinstance(document, str) or not 0 < len(document) <= 512):
        raise ValidationError('Неверный номер документа')
    parent = normalize_code(value.get('setCode'))
    packs = [normalize_code(code) for code in children]
    if parent in packs or len(set(packs)) != len(packs):
        raise ValidationError('Повтор кода внутри набора')
    return dict(id=uid(value.get('id')), environment=environment, inn=inn, status=status,
                setCode=parent, children=packs, documentId=document)


class Catalog:
    def __init__(self, store):
        self.store = store
        with store.connect() as db:
            db.executescript('''
                CREATE TABLE IF NOT EXISTS catalog_sources(
                    id TEXT PRIMARY KEY, label TEXT NOT NULL, live TEXT, pending TEXT,
                    next_part INTEGER NOT NULL, updated REAL);
                CREATE TABLE IF NOT EXISTS catalog_sets(
                    source TEXT NOT NULL, generation TEXT NOT NULL, id TEXT NOT NULL, payload TEXT NOT NULL,
                    PRIMARY KEY(source,generation,id));
                CREATE INDEX IF NOT EXISTS catalog_set_id ON catalog_sets(id);
            ''')

    def publish(self, request):
        if not isinstance(request, dict):
            raise ValidationError('Неверный формат общей базы')
        device, generation = uid(request.get('device')), uid(request.get('snapshot'))
        label, part, last, records = (request.get(key) for key in ('label', 'part', 'last', 'items'))
        if not isinstance(label, str) or not label.strip() or len(label) > 100:
            raise ValidationError('Неверное название устройства')
        if type(part) is not int or not 0 <= part < 4000 or type(last) is not bool:
            raise ValidationError('Неверный номер части общей базы')
        if not isinstance(records, list) or len(records) > PUBLISH_SIZE or (not last and not records):
            raise ValidationError('Неверный размер части общей базы')
        clean = [item(record) for record in records]
        with self.store.lock, self.store.connect() as db:
            db.execute('BEGIN IMMEDIATE')
            source = db.execute('SELECT * FROM catalog_sources WHERE id=?', (device,)).fetchone()
            if source and source['live'] == generation:
                return dict(part=part, complete=True)
            if part == 0:
                db.execute('''INSERT INTO catalog_sources(id,label,pending,next_part) VALUES(?,?,?,0)
                              ON CONFLICT(id) DO UPDATE SET pending=excluded.pending,next_part=0''',
                           (device, label.strip(), generation))
                db.execute('DELETE FROM catalog_sets WHERE source=? AND generation IS NOT ?',
                           (device, source['live'] if source else None))
            elif not source or source['pending'] != generation or source['next_part'] != part:
                raise ValidationError('Часть общей базы пришла вне очереди. Обновите список заново.')
            db.executemany('''INSERT INTO catalog_sets VALUES(?,?,?,?)
                              ON CONFLICT(source,generation,id) DO UPDATE SET payload=excluded.payload''',
                           [(device, generation, record['id'], dumps(record)) for record in clean])
            if last:
                db.execute('UPDATE catalog_sources SET label=?,live=?,pending=NULL,next_part=0,updated=? WHERE id=?',
                           (label.strip(), generation, time.time(), device))
                db.execute('DELETE FROM catalog_sets WHERE source=? AND generation<>?', (device, generation))
            else:
                db.execute('UPDATE catalog_sources SET next_part=? WHERE id=?', (part + 1, device))
        return dict(part=part, complete=last)

    def read(self, request):
        if not isinstance(request, dict):
            raise ValidationError('Неверный запрос поиска')
        after = request.get('cursor')
        after = uid(after) if after is not None else ''
        raw = request.get('codes', [])
        if not isinstance(raw, list) or len(raw) > 50 or any(not isinstance(value, str) for value in raw):
            raise ValidationError('Вставьте код пачки или коробки')
        values = [value.strip().replace('␝', '\x1d') for value in raw if value.strip()]
        codes = list(dict.fromkeys(value if re.fullmatch(r'[!-~]{13}', value) else normalize_code(value)
                                   for value in values))
        # The same UUID can appear on several devices and in the signing queue. Use PC status first.
        sql = '''WITH available(id,payload) AS (
                     SELECT id,payload FROM jobs WHERE id>?
                     UNION ALL
                     SELECT s.id,s.payload FROM catalog_sets s JOIN catalog_sources d
                       ON d.id=s.source AND d.live=s.generation WHERE s.id>?)
                 SELECT DISTINCT id FROM available'''
        params = [after, after]
        predicates = []
        for length in (31, 13):
            group = [code for code in codes if len(code) == length]
            if not group:
                continue
            expression = 'value' if length == 31 else 'substr(value,19)'
            box = "json_extract(payload,'$.setCode')"
            box = box if length == 31 else f'substr({box},19)'
            marks = ','.join('?' for _ in group)
            predicates.append(f"{box} IN ({marks}) OR EXISTS (SELECT 1 FROM json_each(payload,'$.children') WHERE {expression} IN ({marks}))")
            params.extend(group + group)
        if predicates:
            sql += ' WHERE ' + ' OR '.join(predicates)
        sql += ' ORDER BY id LIMIT ?'
        params.append(PAGE_SIZE + 1)
        with self.store.connect() as db:
            db.execute('BEGIN')
            ids = [row['id'] for row in db.execute(sql, params)]
            cursor = ids[PAGE_SIZE - 1] if len(ids) > PAGE_SIZE else None
            ids = ids[:PAGE_SIZE]
            if not ids:
                return dict(items=[], cursor=None, searched=codes)
            args = ','.join('?' for _ in ids)
            found = {}
            for row in db.execute(f'SELECT * FROM jobs WHERE id IN ({args})', ids):
                record = self.store._view(row)
                found[row['id']] = (record, ['ПК'])
            for row in db.execute(f'''SELECT s.id,s.payload,d.label FROM catalog_sets s JOIN catalog_sources d
                                      ON d.id=s.source AND d.live=s.generation
                                      WHERE s.id IN ({args}) ORDER BY d.updated DESC,d.id''', ids):
                record, sources = found.setdefault(row['id'], (json.loads(row['payload']), []))
                if row['label'] not in sources:
                    sources.append(row['label'])
        results = []
        for ident in ids:
            record, sources = found[ident]
            entry = {key: record.get(key) for key in ('id', 'environment', 'inn', 'status', 'setCode', 'children', 'documentId')}
            status = entry['status']
            normalized = [entry['setCode']] + entry['children']
            matches = [code for code in codes if any(code in (value, value[18:]) for value in normalized)]
            results.append(dict(entry, sources=sources, matchedCodes=matches,
                                statusRu=STATUS_RU.get(status, LOCAL_STATUS.get(status, status))))
        return dict(items=results, cursor=cursor, searched=codes)
