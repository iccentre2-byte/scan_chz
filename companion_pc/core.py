"""Set formation for grocery goods. No signing or network action on import/upload.
Contract: True API §§1.5, 4.1.1, 4.1.2.4; read-only doc info v4.
"""
from __future__ import annotations
import base64
import collections
from contextlib import contextmanager, closing
import hashlib
import json
import re
import sqlite3
import threading
import time
import uuid
from pathlib import Path
from typing import Any
from urllib import request, error, parse

VERSION = '1.3.13'
HOSTS = {'production': 'https://markirovka.crpt.ru',
         'sandbox': 'https://markirovka.sandbox.crptech.ru'}
MAX_BYTES = 2_000_000
MAX_SELECTION = 500
FULL_CODE = re.compile(r'01[0-9]{14}21[!-~]{13}\x1d(?:93[!-~]{4}|91[!-~]{4}\x1d92[!-~]{44})')
STATES = {'WAITING_SIGNATURE','SUBMITTING','SUBMITTED','PROCESSING',
          'VERIFIED','REJECTED','UNKNOWN','BLOCKED','CHECK_REQUIRED','CANCELLED_LOCAL','DISAGGREGATED'}
STATUS_RU = {'WAITING_SIGNATURE':'Ожидает подписи на ПК', 'SUBMITTING':'Отправляется',
             'SUBMITTED':'Передан в ЧЗ — результат ещё не проверен', 'PROCESSING':'Последняя проверка: ЧЗ обрабатывает',
             'VERIFIED':'Сформирован: состав проверен', 'REJECTED':'Отклонён ЧЗ',
             'UNKNOWN':'Результат отправки неизвестен — НЕ повторять',
             'BLOCKED':'Не отправлен: требуется исправление',
             'CHECK_REQUIRED':'Требуется проверка результата',
             'CANCELLED_LOCAL':'Отменён на ПК до отправки в ЧЗ',
             'DISAGGREGATED':'Расформирован в ЧЗ'}

class ValidationError(ValueError): pass
class ApiError(RuntimeError):
    def __init__(self, message: str, http_status: int | None = None):
        super().__init__(message)
        self.http_status = http_status


def dumps(x: Any) -> str:
    return json.dumps(x, ensure_ascii=False, separators=(',', ':'), sort_keys=True)


def valid_gtin(s: str) -> bool:
    return (isinstance(s, str) and bool(re.fullmatch(r'[0-9]{14}', s)) and
            sum(int(c) * (3 if i % 2 == 0 else 1) for i,c in enumerate(s[:-1])) % 10
            == (-int(s[-1])) % 10)


def valid_inn(s: str) -> bool:
    if not isinstance(s,str) or not re.fullmatch(r'[0-9]{10}|[0-9]{12}', s): return False
    d=list(map(int,s))
    def check(weights): return sum(a*b for a,b in zip(d,weights))%11%10
    return (check([2,4,10,3,5,9,4,6,8]) == d[9] if len(d)==10 else
            check([7,2,4,10,3,5,9,4,6,8])==d[10] and
            check([3,7,2,4,10,3,5,9,4,6,8])==d[11])


def normalize_code(raw: str) -> str:
    """Grocery only: GS1 AI01 + 14-digit GTIN + AI21 + 13-char serial.
    Do NOT search for '91' inside serials: it is legitimate serial content.
    A full scan without GS is accepted only if suffix starts at known boundary.
    """
    if not isinstance(raw,str) or len(raw)>512: raise ValidationError('Неверный формат кода')
    code=raw.strip(' \r\n\t')
    for prefix in (']d2',']Q3',']C1',']e0'):
        if code.startswith(prefix): code=code[3:]; break
    if code.startswith('(01)'):
        # Only an explicitly delimited human-readable representation.
        m=re.fullmatch(r'\(01\)([0-9]{14})\(21\)(.{13})(?:\((?:91|93)\).*)?',code)
        if not m: raise ValidationError('Неоднозначный код: используйте сканер с GS/FNC1')
        code='01'+m[1]+'21'+m[2]
    head=code.split('\x1d',1)[0]
    if len(head)>31:
        if head[31:33] not in ('91','93'):
            raise ValidationError('Нет разделителя GS после серийного номера')
        head=head[:31]
    if not re.fullmatch(r'01[0-9]{14}21[!-~]{13}',head):
        raise ValidationError('Нужен DataMatrix бакалеи: 01 + GTIN + 21 + 13 символов. SSCC не подходит')
    if not valid_gtin(head[2:16]): raise ValidationError('Ошибочная контрольная цифра GTIN')
    return head


def validate_job(source: Any) -> dict:
    if not isinstance(source,dict) or type(source.get('schemaVersion')) is not int or source.get('schemaVersion')!=1:
        raise ValidationError('Неподдерживаемый формат очереди')
    try: ident=str(uuid.UUID(str(source['id'])))
    except (KeyError,ValueError,TypeError): raise ValidationError('Неверный id задания')
    env=source.get('environment')
    if env not in HOSTS: raise ValidationError('Выберите production или sandbox')
    inn=source.get('inn')
    if not valid_inn(inn): raise ValidationError('Проверьте ИНН и контрольные цифры')
    if source.get('pg')!='grocery':
        raise ValidationError('В этой версии поддерживается только grocery: сухарики и майонезы')
    template=source.get('template') or {}
    if not isinstance(template,dict): raise ValidationError('Неверный шаблон набора')
    gtin=template.get('setGtin')
    expected=template.get('expected')
    if not valid_gtin(gtin) or not isinstance(expected,dict) or not expected:
        raise ValidationError('Заполните GTIN набора и состав из Национального каталога')
    if len(expected)>100 or any(not valid_gtin(k) or type(v)!=int or not 1<=v<=1000
                               for k,v in expected.items()):
        raise ValidationError('Ошибочный состав шаблона')
    if sum(expected.values())>1000: raise ValidationError('Не более 1000 пачек в наборе')
    parent=normalize_code(source.get('setCode'))
    if parent[2:16]!=gtin: raise ValidationError('GTIN отсканированного набора не соответствует шаблону')
    raw=source.get('children')
    if not isinstance(raw,list) or not 1<=len(raw)<=1000: raise ValidationError('Неверный список вложений')
    children=[normalize_code(x) for x in raw]
    if len(set(children))!=len(children) or parent in children:
        raise ValidationError('Повтор кода в наборе')
    if dict(collections.Counter(x[2:16] for x in children))!=expected:
        raise ValidationError('Набор неполный или состав GTIN не совпадает с шаблоном')
    return dict(schemaVersion=1,id=ident,environment=env,inn=inn,pg='grocery',
                template=dict(setGtin=gtin,expected=expected),setCode=parent,children=children)


def validate_full_codes(raw, members):
    if not isinstance(raw, list) or not 1 <= len(raw) <= len(members):
        raise ValidationError('Неверный список полных кодов набора')
    result = {}
    for code in raw:
        if not isinstance(code, str) or not FULL_CODE.fullmatch(code) or code[:31] not in members:
            raise ValidationError('Полный код не совпадает с составом набора или потерян разделитель GS')
        if code[:31] in result:
            raise ValidationError('Повтор полного кода в наборе')
        result[code[:31]] = code
    return result


def product_bytes(job: dict) -> bytes:
    return batch_product_bytes([job])

def validate_batch(jobs: list[dict]) -> list[dict]:
    if not isinstance(jobs,list) or not 1<=len(jobs)<=MAX_SELECTION:
        raise ValidationError(f'Выберите от 1 до {MAX_SELECTION} наборов')
    clean=[validate_job(j) for j in jobs]
    if len({(j['inn'],j['environment'],j['pg'],len(j['setCode'])) for j in clean})!=1:
        raise ValidationError('Один документ: один ИНН, контур и товарная группа, совместимые коды наборов')
    if len({j['id'] for j in clean})!=len(clean): raise ValidationError('Повтор задания в документе')
    seen=set()
    for j in clean:
        codes=[j['setCode']]+j['children']
        if seen.intersection(codes): raise ValidationError('Один код использован в нескольких наборах документа')
        seen.update(codes)
    return clean

def batch_product_bytes(jobs: list[dict]) -> bytes:
    clean=validate_batch(jobs)
    content=dumps({'participantId':clean[0]['inn'],'aggregationUnits':[
        {'unitSerialNumber':j['setCode'],'sntins':j['children']} for j in clean]}).encode('utf-8')
    if len(content)>MAX_BYTES: raise ValidationError('Документ слишком большой; выберите меньше наборов')
    return content


def make_envelope(content: bytes, signature: str, document_type='SETS_AGGREGATION') -> dict:
    if not isinstance(signature,str): raise ValidationError('Подпись должна быть строкой Base64')
    signature=''.join(signature.split())
    try:
        if len(base64.b64decode(signature, validate=True))<32: raise ValueError()
    except (ValueError,TypeError): raise ValidationError('Пустая или неверная подпись УКЭП')
    return dict(document_format='MANUAL',type=document_type,
                product_document=base64.b64encode(content).decode('ascii'),signature=signature)


class Store:
    """Durable idempotent inbox. A scan/upload never signs or submits anything."""
    def __init__(self, path: Path):
        self.path=Path(path); self.path.parent.mkdir(parents=True,exist_ok=True)
        self.lock=threading.RLock()
        with self.connect() as c:
            c.executescript('''
            CREATE TABLE IF NOT EXISTS jobs(id TEXT PRIMARY KEY, payload TEXT NOT NULL,
              digest TEXT NOT NULL, state TEXT NOT NULL, detail TEXT NOT NULL DEFAULT '',
              document_id TEXT, updated REAL NOT NULL);
            CREATE TABLE IF NOT EXISTS reservations(environment TEXT NOT NULL, code TEXT NOT NULL,
              job_id TEXT NOT NULL, PRIMARY KEY(environment,code));
            CREATE TABLE IF NOT EXISTS events(n INTEGER PRIMARY KEY AUTOINCREMENT,
              job_id TEXT, time REAL, state TEXT, detail TEXT);
            CREATE TABLE IF NOT EXISTS box_transfers(job_id TEXT PRIMARY KEY,
              new_scan TEXT NOT NULL, document_id TEXT, finished INTEGER NOT NULL DEFAULT 0);
            CREATE TABLE IF NOT EXISTS box_relabel_requests(job_id TEXT PRIMARY KEY,
              new_scan TEXT NOT NULL, target_id TEXT, issue TEXT NOT NULL DEFAULT '');
            CREATE INDEX IF NOT EXISTS box_relabel_targets ON box_relabel_requests(target_id);
            CREATE TABLE IF NOT EXISTS job_problem_codes(job_id TEXT PRIMARY KEY,
              updated REAL NOT NULL, codes TEXT NOT NULL);
            CREATE TABLE IF NOT EXISTS job_full_codes(job_id TEXT PRIMARY KEY, codes TEXT NOT NULL);
            ''')
            # A crash during POST is never permission to repeat it.
            c.execute("UPDATE jobs SET state='UNKNOWN',detail='ПК был закрыт во время отправки. Сначала проверка ЧЗ.' WHERE state='SUBMITTING'")
    @contextmanager
    def connect(self):
        # Connection.__exit__ commits/rolls back, but does NOT close the handle.
        # Explicit close is required on Windows too (backups and clean shutdown).
        with closing(sqlite3.connect(self.path,timeout=15)) as c:
            c.row_factory=sqlite3.Row
            c.execute('PRAGMA journal_mode=WAL'); c.execute('PRAGMA synchronous=FULL')
            with c:
                yield c
    def enqueue(self, source: dict, *, existing_only=False) -> dict:
        j=validate_job(source); payload=dumps(j); digest=hashlib.sha256(payload.encode()).hexdigest()
        codes=[j['setCode']]+j['children']
        full=validate_full_codes(source['fullCodes'], set(codes)) if 'fullCodes' in source else {}
        if existing_only and not full: raise ValidationError('Нужны полные коды набора')
        with self.lock, self.connect() as c:
            c.execute('BEGIN IMMEDIATE')
            old=c.execute('SELECT * FROM jobs WHERE id=?',(j['id'],)).fetchone()
            if old:
                if old['digest']!=digest: raise ValidationError('Тот же id, но другой состав. Изменение отклонено')
                return self._with_full_receipt(c, self._view(old), full)
            if existing_only: raise KeyError('Набор отсутствует в очереди этого помощника')
            for code in codes:
                other=c.execute('SELECT job_id FROM reservations WHERE environment=? AND code=?',
                                (j['environment'],code)).fetchone()
                if other: raise ValidationError('Код уже зарезервирован заданием '+other[0])
            c.execute('INSERT INTO jobs VALUES(?,?,?,?,?,?,?)',
                      (j['id'],payload,digest,'WAITING_SIGNATURE','Только очередь ПК. В ЧЗ ещё НЕ отправлено.',None,time.time()))
            c.executemany('INSERT INTO reservations VALUES(?,?,?)',
                          [(j['environment'],code,j['id']) for code in codes])
            c.execute('INSERT INTO events(job_id,time,state,detail) VALUES(?,?,?,?)',
                      (j['id'],time.time(),'WAITING_SIGNATURE','Набор принят на ПК'))
            row=c.execute('SELECT * FROM jobs WHERE id=?',(j['id'],)).fetchone()
            return self._with_full_receipt(c, self._view(row), full)

    @staticmethod
    def _with_full_receipt(c, job, full):
        if not full:
            return job
        previous=c.execute('SELECT codes FROM job_full_codes WHERE job_id=?',(job['id'],)).fetchone()
        merged={value[:31]: value for value in json.loads(previous['codes'])} if previous else {}
        if any(key in merged and merged[key]!=value for key,value in full.items()):
            raise ValidationError('У набора уже сохранён другой полный код для того же КИ')
        if not full.keys() <= merged.keys():
            merged.update(full)
            c.execute('INSERT OR REPLACE INTO job_full_codes (job_id,codes) VALUES (?,?)',
                      (job['id'],dumps(list(merged.values()))))
        return dict(job, fullCodesAccepted=len(full))
    @staticmethod
    def _view(row):
        p=json.loads(row['payload'])
        return {**p,'status':row['state'],'detail':row['detail'],
                'documentId':row['document_id'],'payloadHash':row['digest'],'updated':row['updated']}
    def get(self, ident: str) -> dict:
        with self.connect() as c: row=c.execute('SELECT * FROM jobs WHERE id=?',(ident,)).fetchone()
        if not row: raise KeyError('Задание не найдено')
        return self._view(row)
    def get_many(self, idents) -> list[dict]:
        if not idents or len(idents)>MAX_SELECTION: raise ValidationError('Неверный размер выбора')
        with self.connect() as c:
            rows={r['id']:r for r in c.execute('SELECT * FROM jobs WHERE id IN ('+','.join('?' for _ in idents)+')',idents)}
        if any(i not in rows for i in idents): raise KeyError('Задание не найдено')
        return [self._view(rows[i]) for i in idents]
    def all(self, *, include_problem_codes=False) -> list[dict]:
        with self.connect() as c:
            if not include_problem_codes:
                return [self._view(r) for r in c.execute('SELECT * FROM jobs ORDER BY updated DESC')]
            rows=c.execute('''SELECT jobs.*, diagnostics.codes AS problem_codes,
                COALESCE(json_array_length(retained.codes), 0) AS full_count FROM jobs
                LEFT JOIN job_problem_codes AS diagnostics ON jobs.id=diagnostics.job_id
                AND jobs.updated=diagnostics.updated
                LEFT JOIN job_full_codes AS retained ON jobs.id=retained.job_id ORDER BY jobs.updated DESC''')
            result=[]
            for row in rows:
                job=self._view(row)
                job['fullCodeCount']=row['full_count']
                if job['status']=='BLOCKED' and not job['documentId']:
                    saved=row['problem_codes']
                    job['problemCodes']=(json.loads(saved) if saved is not None else
                                         problem_codes_from_issues(job['children'], job['detail'].splitlines()))
                result.append(job)
            return result

    def export_full_codes(self, ids, *, problems_only=False):
        if not isinstance(ids,list) or not 1<=len(ids)<=10_000 or any(not isinstance(x,str) for x in ids):
            raise ValidationError('Выберите от 1 до 10 000 наборов')
        try: ids=list(dict.fromkeys(str(uuid.UUID(x)) for x in ids))
        except ValueError: raise ValidationError('Неверный номер набора') from None
        exported={}
        missing=set()
        with self.connect() as c:
            c.execute('BEGIN')
            for ident in ids:
                row=c.execute('''SELECT jobs.*, retained.codes AS full_codes, diagnostics.codes AS problem_codes
                    FROM jobs LEFT JOIN job_full_codes AS retained ON jobs.id=retained.job_id
                    LEFT JOIN job_problem_codes AS diagnostics ON jobs.id=diagnostics.job_id AND jobs.updated=diagnostics.updated
                    WHERE jobs.id=?''',(ident,)).fetchone()
                if row is None: raise ValidationError('Набор исчез из очереди. Обновите список')
                job=self._view(row)
                if problems_only:
                    if job['status']!='BLOCKED' or job['documentId']: continue
                    stored=row['problem_codes']
                    wanted=json.loads(stored) if stored is not None else problem_codes_from_issues(job['children'],job['detail'].splitlines())
                else:
                    wanted=[job['setCode']]+job['children']
                full={code[:31]:code for code in json.loads(row['full_codes'] or '[]')}
                for code in wanted:
                    if code in full: exported[full[code]]=None
                    else: missing.add((job['environment'],code))
        if sum(len(code) + 12 for code in exported)>10*MAX_BYTES:
            raise ValidationError('Файл слишком большой. Выберите меньше наборов')
        return {'codes':list(exported),'missing':len(missing)}
    def change(self, ident, state, detail='', document_id=None, allowed=None, *, problem_codes=None):
        if state not in STATES: raise ValidationError('Неверное состояние')
        with self.lock,self.connect() as c:
            c.execute('BEGIN IMMEDIATE')
            row=c.execute('SELECT * FROM jobs WHERE id=?',(ident,)).fetchone()
            if not row: raise KeyError(ident)
            if allowed is not None and row['state'] not in allowed:
                raise ValidationError('Действие запрещено в состоянии '+row['state'])
            doc=document_id or row['document_id']
            now=time.time()
            c.execute('UPDATE jobs SET state=?,detail=?,document_id=?,updated=? WHERE id=?',
                      (state,str(detail)[:16000],doc,now,ident))
            if problem_codes is not None:
                c.execute('''INSERT INTO job_problem_codes(job_id,updated,codes) VALUES(?,?,?)
                    ON CONFLICT(job_id) DO UPDATE SET updated=excluded.updated,codes=excluded.codes''',
                    (ident,now,dumps(problem_codes)))
            c.execute('INSERT INTO events(job_id,time,state,detail) VALUES(?,?,?,?)',
                      (ident,time.time(),state,str(detail)[:16000]))
        return self.get(ident)
    def cancel_unsent(self, ident: str, expected_hash: str):
        with self.lock,self.connect() as c:
            c.execute('BEGIN IMMEDIATE')
            row=c.execute('SELECT * FROM jobs WHERE id=?',(ident,)).fetchone()
            if not row or row['digest']!=expected_hash: raise ValidationError('Задание изменилось или не найдено')
            if row['state'] not in {'WAITING_SIGNATURE','BLOCKED'} or row['document_id']:
                raise ValidationError('Можно отменить только набор, который ещё не отправлялся в ЧЗ')
            c.execute("UPDATE jobs SET state='CANCELLED_LOCAL',detail='Отменён пользователем на ПК. В ЧЗ не отправлялся.',updated=? WHERE id=?",(time.time(),ident))
            c.execute('DELETE FROM reservations WHERE job_id=?',(ident,))
            c.execute('INSERT INTO events(job_id,time,state,detail) VALUES(?,?,?,?)',(ident,time.time(),'CANCELLED_LOCAL','Локальная отмена до отправки'))
        return self.get(ident)
    def replace_child(self, ident, expected_hash, old, new):
        return self._replace_code(ident, expected_hash, new, old_child=normalize_code(old))

    def replace_box(self, ident, expected_hash, new):
        return self._replace_code(ident, expected_hash, new)

    def relabel_sources(self, old):
        old=normalize_code(old)
        with self.connect() as c:
            rows=c.execute('''SELECT j.* FROM jobs j JOIN reservations r ON r.job_id=j.id
                WHERE r.code=? AND json_extract(j.payload,'$.setCode')=?
                AND j.state IN ('VERIFIED','DISAGGREGATED')''',(old,old))
            return [self._view(row) for row in rows]

    def request_relabel(self, ident, old, new_scan):
        old=normalize_code(old)
        new=normalize_code(new_scan)
        if old==new: raise ValidationError('Новый код совпадает со старым')
        with self.lock,self.connect() as c:
            c.execute('BEGIN IMMEDIATE')
            row=c.execute('SELECT * FROM jobs WHERE id=?',(ident,)).fetchone()
            if not row: raise ValidationError('Набор не найден в очереди этого помощника')
            job=self._view(row)
            if job['setCode']!=old: raise ValidationError('Старый код не совпадает с набором на ПК')
            previous=c.execute('SELECT new_scan FROM box_relabel_requests WHERE job_id=?',(ident,)).fetchone()
            if previous:
                if normalize_code(previous['new_scan'])!=new:
                    raise ValidationError('Для старого кода уже есть заявка с другой этикеткой')
            else:
                if job['status']!='VERIFIED': raise ValidationError('Сначала подтвердите формирование набора в ЧЗ на ПК')
                if c.execute('SELECT 1 FROM box_transfers WHERE job_id=?',(ident,)).fetchone():
                    raise ValidationError('По этому набору уже начата замена в помощнике. Откройте его карточку на ПК')
                validate_job(dict(job,setCode=new))
                self.ensure_free_code(c,job['environment'],new)
                c.execute('INSERT INTO reservations VALUES (?,?,?)',(job['environment'],new,ident))
                c.execute('INSERT INTO box_relabel_requests(job_id,new_scan) VALUES (?,?)',(ident,new_scan))
        return self.relabel_request(ident)

    def relabel_request(self, ident):
        with self.connect() as c:
            return c.execute('SELECT * FROM box_relabel_requests WHERE job_id=?',(ident,)).fetchone()

    def is_relabel_target(self, ident):
        with self.connect() as c:
            return c.execute('SELECT 1 FROM box_relabel_requests WHERE target_id=?',(ident,)).fetchone() is not None

    def relabel_targets(self):
        with self.connect() as c:
            return {row['target_id'] for row in c.execute('SELECT target_id FROM box_relabel_requests WHERE target_id IS NOT NULL')}

    def relabel_requests(self, ident=None):
        with self.connect() as c:
            rows=c.execute('''SELECT r.*, source.payload, x.document_id AS disaggregation_id,
                x.job_id AS attempt, target.document_id AS formation_id, target.state AS target_state,
                target.detail AS target_detail
                FROM box_relabel_requests r JOIN jobs source ON source.id=r.job_id
                LEFT JOIN box_transfers x ON x.job_id=r.job_id
                LEFT JOIN jobs target ON target.id=r.target_id
                WHERE (? IS NULL OR r.job_id=?) ORDER BY source.updated DESC''',(ident,ident)).fetchall()
        result=[]
        for row in rows:
            source=json.loads(row['payload'])
            result.append(dict(jobId=row['job_id'],oldCode=source['setCode'],newCode=normalize_code(row['new_scan']),
                inn=source['inn'],environment=source['environment'],issue=row['issue'],started=row['attempt'] is not None,
                disaggregationId=row['disaggregation_id'],formationId=row['formation_id'],
                targetId=row['target_id'],targetState=row['target_state'],targetDetail=row['target_detail']))
        return result

    def relabel_issue(self, ident, issue):
        with self.lock,self.connect() as c:
            c.execute('UPDATE box_relabel_requests SET issue=? WHERE job_id=?',(issue,ident))

    def cancel_relabel(self, job):
        with self.lock,self.connect() as c:
            c.execute('BEGIN IMMEDIATE')
            request=c.execute('SELECT new_scan FROM box_relabel_requests WHERE job_id=?',(job['id'],)).fetchone()
            if not request or c.execute('SELECT 1 FROM box_transfers WHERE job_id=?',(job['id'],)).fetchone():
                raise ValidationError('Отменить можно только заявку до отправки расформирования')
            c.execute('DELETE FROM reservations WHERE environment=? AND code=? AND job_id=?',
                      (job['environment'],normalize_code(request['new_scan']),job['id']))
            c.execute('DELETE FROM box_relabel_requests WHERE job_id=?',(job['id'],))

    def box_transfer(self, ident):
        with self.connect() as c:
            return c.execute('SELECT * FROM box_transfers WHERE job_id=? AND finished=0',(ident,)).fetchone()

    def pending_box_transfers(self):
        with self.connect() as c:
            rows=c.execute('SELECT job_id,new_scan,document_id FROM box_transfers WHERE finished=0').fetchall()
        return {row['job_id']:{'newCode':normalize_code(row['new_scan']),'documentId':row['document_id']} for row in rows}

    def start_box_transfer(self, job, new_scan):
        """Reserve both labels and persist the intent before any submit attempt."""
        with self.lock,self.connect() as c:
            c.execute('BEGIN IMMEDIATE')
            row=c.execute('SELECT state,digest FROM jobs WHERE id=?',(job['id'],)).fetchone()
            if not row or row['state']!='VERIFIED' or row['digest']!=job['payloadHash']:
                raise ValidationError('Исходный набор изменился')
            new=normalize_code(new_scan)
            staged=c.execute('SELECT new_scan FROM box_relabel_requests WHERE job_id=?',(job['id'],)).fetchone()
            if staged:
                if normalize_code(staged['new_scan'])!=new: raise ValidationError('Новый код отличается от заявки ТСД')
            else:
                self.ensure_free_code(c,job['environment'],new)
                c.execute('INSERT INTO reservations VALUES (?,?,?)',(job['environment'],new,job['id']))
            c.execute('INSERT INTO box_transfers(job_id,new_scan) VALUES (?,?)',(job['id'],new_scan))

    def save_box_transfer_document(self, ident, document_id):
        with self.lock,self.connect() as c:
            c.execute('UPDATE box_transfers SET document_id=? WHERE job_id=? AND finished=0',(document_id,ident))

    def finish_box_transfer(self, job, new_scan):
        return self._replace_code(job['id'],job['payloadHash'],new_scan,registered=True)

    @staticmethod
    def ensure_free_code(c, environment, code):
        other=c.execute('SELECT job_id FROM reservations WHERE environment=? AND code=?',(environment,code)).fetchone()
        if other: raise ValidationError('Новый КИЗ уже зарезервирован другим заданием: '+other[0])

    def _replace_code(self, ident, expected_hash, new, *, old_child=None, registered=False):
        """Archive the old job and create the corrected draft in a single transaction."""
        replacing_box=old_child is None
        allowed={'VERIFIED'} if registered else {'WAITING_SIGNATURE','BLOCKED'} if replacing_box else {'BLOCKED'}
        with self.lock,self.connect() as c:
            c.execute('BEGIN IMMEDIATE')
            row=c.execute('SELECT * FROM jobs WHERE id=?',(ident,)).fetchone()
            if not row or row['digest']!=expected_hash or row['state'] not in allowed or (row['document_id'] and not registered):
                raise ValidationError('Набор изменился или больше недоступен для замены')
            transfer=None
            if registered:
                transfer=c.execute('SELECT * FROM box_transfers WHERE job_id=? AND finished=0',(ident,)).fetchone()
                if not transfer: raise ValidationError('Нет незавершённой замены')
            scanned=new.strip(' \r\n\t') if isinstance(new,str) else ''
            if scanned.startswith((']d2',']Q3',']C1',']e0')): scanned=scanned[3:]
            new=normalize_code(new)
            j=json.loads(row['payload'])
            old=j['setCode'] if replacing_box else old_child
            if old==new: raise ValidationError('Новый код совпадает со старым')
            if replacing_box:
                j['setCode']=new
            else:
                if old not in j['children']: raise ValidationError('Старый КИЗ отсутствует в составе')
                j['children']=[new if code==old else code for code in j['children']]
            j['id']=str(uuid.uuid4());j=validate_job(j)
            now=time.time()
            label='кода коробки' if replacing_box else 'КИЗ'
            detail=f'Локальная замена {label}. {old} → {new}. Новое задание {j["id"]}'
            archived='CANCELLED_LOCAL'
            if transfer:
                if new!=normalize_code(transfer['new_scan']): self.ensure_free_code(c,j['environment'],new)
                archived='DISAGGREGATED'
                detail=f'Расформирован в ЧЗ. {old} → {new}. Новое задание {j["id"]}'
                if transfer['document_id']: detail+=f'. Документ расформирования {transfer["document_id"]}'
                c.execute('UPDATE box_transfers SET finished=1 WHERE job_id=?',(ident,))
                c.execute('UPDATE box_relabel_requests SET target_id=? WHERE job_id=?',(j['id'],ident))
                c.execute('DELETE FROM reservations WHERE job_id=? AND code<>?',(ident,old))
            else:
                self.ensure_free_code(c,j['environment'],new)
                c.execute('DELETE FROM reservations WHERE job_id=?',(ident,))
            c.execute('UPDATE jobs SET state=?,detail=?,updated=? WHERE id=?',(archived,detail,now,ident))
            payload=dumps(j); digest=hashlib.sha256(payload.encode()).hexdigest()
            c.execute('INSERT INTO jobs VALUES(?,?,?,?,?,?,?)',(j['id'],payload,digest,'WAITING_SIGNATURE','Создано исправленное задание. В ЧЗ не отправлено.',None,now))
            saved=c.execute('SELECT codes FROM job_full_codes WHERE job_id=?',(ident,)).fetchone()
            retained=[code for code in json.loads(saved['codes']) if code[:31]!=old] if saved else []
            if FULL_CODE.fullmatch(scanned): retained.append(scanned)
            if retained:
                c.execute('INSERT INTO job_full_codes (job_id,codes) VALUES (?,?)',(j['id'],dumps(retained)))
            c.executemany('INSERT INTO reservations VALUES(?,?,?)',[(j['environment'],code,j['id']) for code in [j['setCode']]+j['children']])
            c.executemany('INSERT INTO events(job_id,time,state,detail) VALUES(?,?,?,?)',[(ident,now,archived,detail),(j['id'],now,'WAITING_SIGNATURE','Замена из '+ident)])
        return self.get(j['id'])

    def change_many(self, jobs, state, detail='', document_id=None, allowed=None):
        """Commit every batch member before POST, or change none of them."""
        if state not in STATES or not jobs: raise ValidationError('Неверное состояние или пустой документ')
        if len({j['id'] for j in jobs})!=len(jobs): raise ValidationError('Повтор задания')
        with self.lock,self.connect() as c:
            c.execute('BEGIN IMMEDIATE')
            rows=[]
            for j in jobs:
                row=c.execute('SELECT * FROM jobs WHERE id=?',(j['id'],)).fetchone()
                if not row or row['digest']!=j['payloadHash']: raise ValidationError('Состав изменился; документ не отправлен')
                if allowed is not None and row['state'] not in allowed:
                    raise ValidationError('Действие запрещено в состоянии '+row['state'])
                rows.append(row)
            now=time.time();message=str(detail)[:16000]
            for row in rows:
                doc=document_id or row['document_id']
                c.execute('UPDATE jobs SET state=?,detail=?,document_id=?,updated=? WHERE id=?',
                    (state,message,doc,now,row['id']))
                c.execute('INSERT INTO events(job_id,time,state,detail) VALUES(?,?,?,?)',
                    (row['id'],now,state,message))
        return self.get_many([j['id'] for j in jobs])
    def backup(self, destination: Path):
        with self.lock,self.connect() as src,closing(sqlite3.connect(destination)) as dest:
            src.backup(dest)


class NoRedirect(request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        raise ApiError('Перенаправление API отклонено. Токен не передан другому адресу.', code)


class TrueApi:
    def __init__(self, environment: str, token: str=''):
        self.host=HOSTS[environment]; self.token=token
        self.opener=request.build_opener(NoRedirect())
    def call(self, method, path, payload=None, version=3, auth=True):
        headers={'Accept':'application/json, text/plain, application/octet-stream','Content-Type':'application/json; charset=utf-8'}
        if auth:
            if not self.token: raise ApiError('Не выполнен вход по УКЭП на ПК')
            headers['Authorization']='Bearer '+self.token
        req=request.Request(self.host+f'/api/v{version}/true-api'+path,
                            data=None if payload is None else dumps(payload).encode(),
                            headers=headers,method=method)
        try:
            with self.opener.open(req,timeout=45) as resp:
                content=resp.read(8_000_001)
                if len(content)>8_000_000: raise ApiError('Слишком большой ответ API')
                text=content.decode('utf-8-sig')
                try: return json.loads(text)
                except json.JSONDecodeError:
                    try: return str(uuid.UUID(text.strip()))
                    except ValueError: raise ApiError('API вернул не JSON: '+text[:500])
        except error.HTTPError as e:
            detail=e.read(8000).decode('utf-8',errors='replace')
            raise ApiError(f'HTTP {e.code}: {detail}',e.code) from e
        except (error.URLError,TimeoutError,OSError) as e:
            raise ApiError('Сетевая ошибка: '+str(e)) from e
    def authenticate(self, signer, inn):
        challenge=self.call('GET','/auth/key',auth=False)
        if not isinstance(challenge,dict) or not isinstance(challenge.get('data'),str):
            raise ApiError('Неожиданный ответ /auth/key')
        # Sign UTF-8 bytes of the data string, with ATTACHED signature for login.
        signed=signer.sign(challenge['data'].encode('utf-8'),detached=False)
        result=self.call('POST','/auth/simpleSignIn',dict(uuid=challenge['uuid'],data=signed,
                         inn=inn,unitedToken=True),auth=False)
        token=(result.get('token') or result.get('uuidToken')) if isinstance(result,dict) else None
        if not isinstance(token,str) or not token or '\r' in token or '\n' in token:
            raise ApiError('Не получен токен True API. Проверьте регистрацию, полномочия сертификата и выбранный ИНН.')
        self.token=token
    def inspect_codes(self, codes: list[str], pg='grocery') -> dict[str,dict]:
        """Read-only endpoint. Retain the per-code API envelope including errors."""
        result={}
        for start in range(0,len(codes),100):
            chunk=codes[start:start+100]
            raw=self.call('POST','/cises/info?'+parse.urlencode({'pg':pg}),chunk)
            if not isinstance(raw,list): raise ApiError('Неожиданный формат /cises/info')
            for item in raw:
                if not isinstance(item,dict): raise ApiError('Неверный элемент /cises/info')
                info=item.get('cisInfo')
                requested=item.get('requestedCis')
                actual=info.get('cis') if isinstance(info,dict) else None
                try: cis=normalize_code(requested or actual)
                except ValidationError as e: raise ApiError('Ответ ЧЗ не удалось связать с запрошенным КИЗ') from e
                if cis not in chunk or cis in result: raise ApiError('ЧЗ вернул чужой или дублирующийся КИЗ')
                if actual and normalize_code(actual)!=cis: raise ApiError('Идентификаторы в ответе ЧЗ не совпадают')
                result[cis]={'info':info if isinstance(info,dict) else None,'raw':item,
                             'error':None if isinstance(info,dict) else 'ЧЗ не вернул сведения о коде: '+dumps(item)}
            for code in chunk:
                result.setdefault(code,{'info':None,'raw':None,'error':'ЧЗ не вернул этот код в ответе'})
        return result
    def codes(self, codes: list[str], pg='grocery') -> dict[str,dict]:
        records=self.inspect_codes(codes,pg)
        for code,record in records.items():
            if record['error']: raise ApiError('КИЗ '+code+': '+record['error'][:1500])
        return {code:r['info'] for code,r in records.items()}
    def document_info(self, ident: str, pg='grocery'):
        ident=str(uuid.UUID(ident))
        return self.call('GET',f'/doc/{ident}/info?'+parse.urlencode({'pg':pg}),version=4)


def child_codes(info: dict) -> set[str] | None:
    raw=info.get('child')
    if raw is None: raw=info.get('children')
    if raw is None: return None
    if not isinstance(raw,list): raise ApiError('Неожиданный формат вложений в ответе ЧЗ')
    result=[]
    for x in raw:
        code=x if isinstance(x,str) else (x.get('cis') if isinstance(x,dict) else None)
        if not isinstance(code,str): raise ApiError('Неожиданный формат кода вложения')
        result.append(normalize_code(code))
    if len(result)!=len(set(result)): raise ApiError('Повтор вложений в ответе ЧЗ')
    return set(result)


STATUS_CODE_RU={'INTRODUCED':'В обороте','APPLIED':'Нанесён','EMITTED':'Эмитирован',
                'RETIRED':'Выбыл','WRITTEN_OFF':'Списан'}

def status_label(value):
    return STATUS_CODE_RU.get(value,str(value)) if isinstance(value,str) else 'не возвращён'

def problem_codes_from_issues(children, issues):
    reported=set()
    for issue in issues:
        prefix, separator, _=issue.partition(' · ')
        if separator and prefix.startswith('КИЗ '): reported.add(prefix[4:])
    return [code for code in children if code in reported]

def pack_code_issues(record):
    info=record.get('info')
    if not isinstance(info,dict): return [record.get('error') or 'Нет сведений от ЧЗ']
    issues=[]
    status=info.get('status')
    if status!='INTRODUCED':
        issues.append(f'Требуется «В обороте»; фактически: {status_label(status)} ({status or "нет поля status"})')
    if info.get('packageType')!='UNIT' and info.get('packType')!='UNIT':
        issues.append('Требуется тип UNIT; фактически: '+str(info.get('packageType') or info.get('packType')))
    parent=info.get('parent') or info.get('parentCis')
    if parent: issues.append('Уже вложен в агрегат: '+str(parent))
    if info.get('statusEx') not in (None,'','EMPTY','WAIT_TRANSFER_TO_OWNER'):
        issues.append('Особое состояние: '+str(info.get('statusEx')))
    return issues

def preflight_errors(job, records):
    """Collect ALL failures, with exact parent/child code and actual status."""
    j=validate_job(job); errors=[]
    for code in [j['setCode']]+j['children']:
        record=records.get(code,{})
        if code!=j['setCode']:
            errors.extend(f'КИЗ {code} · {reason}' for reason in pack_code_issues(record))
            continue
        info=record.get('info')
        def add(reason):
            errors.append(f'КИН {code} · {reason}')
        if not isinstance(info,dict):
            add(record.get('error') or 'Нет сведений от ЧЗ'); continue
        status=info.get('status')
        expected='APPLIED'
        if status!=expected:
            add(f'Требуется «{status_label(expected)}»; фактически: {status_label(status)} ({status or "нет поля status"})')
        if info.get('ownerInn')!=j['inn']: add('Код набора не принадлежит вашему ИНН; владелец: '+str(info.get('ownerInn')))
        expected_type='SET'
        if info.get('packageType')!=expected_type and info.get('packType')!=expected_type:
            add('Требуется тип '+expected_type+'; фактически: '+str(info.get('packageType') or info.get('packType')))
        if info.get('emissionType')!='LOCAL': add('Тип эмиссии должен быть LOCAL; фактически: '+str(info.get('emissionType')))
        parent=info.get('parent') or info.get('parentCis')
        if parent: add('Уже вложен в агрегат: '+str(parent))
        try:
            if child_codes(info): add('Набор уже содержит вложения')
        except (ApiError,ValidationError) as e: add(str(e))
        if info.get('statusEx') not in (None,'','EMPTY','WAIT_TRANSFER_TO_OWNER'):
            add('Особое состояние: '+str(info.get('statusEx')))
    return errors

def inspect_with_api(api,codes):
    # The fallback allows in-process fake APIs used by tests.
    if hasattr(api,'inspect_codes'): return api.inspect_codes(codes)
    return {code:{'info':info,'raw':info,'error':None} for code,info in api.codes(codes).items()}

def preflight(job: dict, info: dict[str,dict]):
    errors=preflight_errors(job,{k:{'info':v} for k,v in info.items()})
    if errors: raise ValidationError('КИН набора '+job['setCode']+'\n'+'\n'.join(errors))


def verify_set(job: dict, info: dict[str,dict]) -> None:
    j=validate_job(job); i=info[j['setCode']]
    if i.get('status')!='INTRODUCED' or i.get('ownerInn')!=j['inn']:
        raise ValidationError('Не подтверждены статус/владелец сформированного набора')
    if i.get('packageType')!='SET' and i.get('packType')!='SET':
        raise ValidationError('В ЧЗ не подтверждён тип SET')
    children=child_codes(i)
    if children is None: raise ValidationError('ЧЗ не вернул полный список вложений. Успех не подтверждён')
    if children!=set(j['children']): raise ValidationError('Состав набора в ЧЗ не совпадает со сканированием')


def document_status(raw: Any) -> tuple[str,str]:
    if isinstance(raw,list) and len(raw)==1: raw=raw[0]
    if not isinstance(raw,dict): return ('UNRECOGNIZED',str(raw)[:1500])
    status=raw.get('status')
    if not isinstance(status,str): return ('UNRECOGNIZED',dumps(raw)[:3000])
    detail=raw.get('downloadDesc') or raw.get('errorMessage') or raw.get('errors') or ''
    return status, detail if isinstance(detail,str) else dumps(detail)


class Engine:
    def __init__(self,store: Store): self.store=store

    def transfer_registered_box(self, job, new_scan, api, signer):
        saved=self.store.box_transfer(job['id'])
        if saved and not new_scan:
            new_scan=saved['new_scan']
        elif saved and new_scan==normalize_code(saved['new_scan']):
            new_scan=saved['new_scan']  # Preserve the original full scan on a plain status check.
        if job['status']!='VERIFIED': raise ValidationError('Набор уже не доступен для замены')
        new=normalize_code(new_scan)
        old=job['setCode']
        if new==old: raise ValidationError('Новый код совпадает со старым')
        target=validate_job(dict(job,setCode=new))
        records=inspect_with_api(api,[old,new,*job['children']])
        source=records[old].get('info') or {}
        if source.get('ownerInn')!=job['inn'] or 'SET' not in (source.get('packageType'),source.get('packType')):
            raise ValidationError('ЧЗ не подтвердил тип и владельца старого кода коробки')
        if source.get('parent') or source.get('parentCis'):
            raise ValidationError('Старый набор вложен в другую упаковку. Сначала извлеките его в ЧЗ')
        children=child_codes(source)
        released=not children and source.get('status') in {'DISAGGREGATION','RETIRED','WRITTEN_OFF'}
        if saved and not released:
            if not saved['document_id']:
                return 'Ответ на отправку не сохранён. Проверьте документ в ЛК ЧЗ. Повторной отправки не будет.'
            try:
                status,detail=document_status(api.document_info(saved['document_id']))
            except ApiError as e:
                if e.http_status!=404: raise
                return 'Документ пока не найден. Проверьте его в ЛК ЧЗ или повторите проверку позже.'
            if status in {'CHECKED_NOT_OK','PARSE_ERROR','PROCESSING_ERROR','CANCELLED'}:
                raise ValidationError(f'ЧЗ отклонил расформирование ({status}). {detail}\nПроверьте документ в ЛК ЧЗ. После ручного расформирования нажмите «Проверить расформирование».')
            if status!='CHECKED_OK' or children:
                return 'ЧЗ пока не подтвердил освобождение состава. Повторите проверку позже.'
            released=True
        if released:
            if saved and any(
                (info.get('parent') or info.get('parentCis'))==old
                for code in job['children'] if (info:=records[code].get('info'))
            ):
                return 'ЧЗ пока показывает пачки в старой коробке. Ожидается обновление состава.'
            issues=preflight_errors(target,records)
            if issues: raise ValidationError('\n'.join(issues))
            if not saved: self.store.start_box_transfer(job,new_scan)
            self.store.finish_box_transfer(job,new_scan)
            return 'Состав перенесён. Новый набор находится во вкладке «Ожидают подписи».'

        verify_set(job,{old:source})
        if source.get('statusEx') not in (None,'','EMPTY','WAIT_TRANSFER_TO_OWNER'):
            raise ValidationError('Особое состояние старого набора: '+str(source['statusEx']))
        # Before signing, confirm each pack belongs to the old box and is eligible once removed.
        detached=dict(records)
        for code in job['children']:
            info=(records[code].get('info') or {}).copy()
            parent=info.pop('parent',None) or info.get('parentCis')
            if not parent or normalize_code(parent)!=old:
                raise ValidationError('ЧЗ не подтвердил вложение в старую коробку: '+code)
            info.pop('parentCis',None)
            detached[code]={'info':info}
        issues=preflight_errors(target,detached)
        if issues: raise ValidationError('\n'.join(issues))
        content=dumps({'participant_inn':job['inn'],'products_list':[{'uitu':old}]}).encode('utf-8')
        envelope=make_envelope(content,signer.sign(content,detached=True),'DISAGGREGATION_DOCUMENT')
        self.store.start_box_transfer(job,new_scan)
        try:
            result=api.call('POST','/lk/documents/create?pg=grocery',envelope)
            if isinstance(result,dict):
                result=result.get('value') or result.get('document_id') or result.get('documentId')
            document_id=str(uuid.UUID(str(result)))
        except Exception as e:
            raise ValidationError('Приём документа не подтверждён. Используйте «Проверить расформирование». '+str(e)) from e
        self.store.save_box_transfer_document(job['id'],document_id)
        return 'Документ расформирования принят. Когда ЧЗ обработает его, нажмите «Проверить расформирование».'

    def advance_relabel(self, source, api, signer):
        """Use a single explicit PC approval for both documents. Return True while release is pending."""
        request=self.store.relabel_request(source['id'])
        if not request: raise ValidationError('Заявка с ТСД уже отсутствует')
        if not request['target_id']:
            self.transfer_registered_box(source,request['new_scan'],api,signer)
            request=self.store.relabel_request(source['id'])
            if not request['target_id']: return True
        target=self.store.get(request['target_id'])
        if target['status'] in {'WAITING_SIGNATURE','BLOCKED'} and not target['documentId']:
            self.submit_document([target['id']],api,signer)
        return False

    def submit(self, ident: str, api: TrueApi, signer):
        return self.submit_many([ident],api,signer)[0]
    def submit_many(self, idents: list[str], api: TrueApi, signer):
        self.submit_document(idents,api,signer)
        return self.refresh_many(idents,api)
    def check_unsent(self, idents, api):
        """Read only in ЧЗ; update individual queue rows, never sign/submit."""
        jobs=self.store.get_many(idents);validate_batch(jobs)
        if any(j['status'] not in {'WAITING_SIGNATURE','BLOCKED'} or j['documentId'] for j in jobs):
            raise ValidationError('Предварительно проверяются только неотправленные наборы')
        records=inspect_with_api(api,[code for j in jobs for code in [j['setCode']]+j['children']])
        failed=[]
        for j in jobs:
            issues=preflight_errors(j,records)
            if issues:
                detail='КИН набора '+j['setCode']+'\n'+'\n'.join(issues)
                state='BLOCKED'
                failed.append({'setCode':j['setCode'],'errors':issues})
            else:
                detail='Предварительная проверка ЧЗ пройдена. Ожидает подписи; не отправлен.'
                state='WAITING_SIGNATURE'
            if issues or j['status']!=state or j.get('detail')!=detail:
                codes=problem_codes_from_issues(j['children'],issues) if issues else None
                self.store.change(j['id'],state,detail,allowed={'WAITING_SIGNATURE','BLOCKED'},problem_codes=codes)
        return failed

    def submit_document(self, idents: list[str], api: TrueApi, signer):
        """Return after the document ID is saved. Checking its result is a separate operation."""
        jobs=self.store.get_many(idents)
        validate_batch(jobs)
        if any(j['status'] not in {'WAITING_SIGNATURE','BLOCKED'} or j['documentId'] for j in jobs):
            raise ValidationError('Повторная отправка запрещена. Сначала проверка существующего документа')
        failed=self.check_unsent(idents,api)
        if failed:
            raise ValidationError(f'Документ НЕ отправлен: проблемных наборов {len(failed)} из {len(jobs)}. '
                                  f'Остальные {len(jobs)-len(failed)} ожидают подписи. '
                                  'Откройте «Проблемы / отменённые» — там полные КИЗ и КИН.')
        content=batch_product_bytes(jobs)
        signature=signer.sign(content,detached=True)
        envelope=make_envelope(content,signature)
        if len(dumps(envelope).encode('utf-8'))>MAX_BYTES:
            raise ValidationError('Подписанный документ слишком большой; выберите меньше наборов')
        # Persist BEFORE starting POST. Never auto-retry this operation.
        self.store.change_many(jobs,'SUBMITTING',f'Подписан общий документ: {len(jobs)} наборов. Начата отправка.',allowed={'WAITING_SIGNATURE','BLOCKED'})
        try:
            result=api.call('POST','/lk/documents/create?pg=grocery',envelope)
            if isinstance(result,dict):
                result=result.get('value') or result.get('document_id') or result.get('documentId')
            doc_id=str(uuid.UUID(str(result)))
        except Exception as e:
            self.store.change_many(jobs,'UNKNOWN',str(e)+'\nАвтоповтор всего документа запрещён. Проверьте наборы/документы ЧЗ.',allowed={'SUBMITTING'})
            raise
        self.store.change_many(jobs,'SUBMITTED',f'ЧЗ принял общий документ: {len(jobs)} наборов. Результат ещё не подтверждён.',doc_id,allowed={'SUBMITTING'})
        return doc_id
    def refresh_many(self, idents, api):
        jobs=self.store.get_many(idents)
        validate_batch(jobs)
        groups=collections.defaultdict(list)
        for j in jobs:
            if j['status'] not in {'CANCELLED_LOCAL','VERIFIED','DISAGGREGATED'}:
                groups[j['documentId']].append(j)
        for doc,group in groups.items():
            if not doc:
                # Refresh is read-only. Expired authorization/network errors must reach the
                # connection diagnostics without turning unsent jobs into unknown submissions.
                info=api.codes([j['setCode'] for j in group])
                for j in group:
                    try: verify_set(j,info)
                    except (ValidationError,ApiError) as e:
                        if j['status'] in {'WAITING_SIGNATURE','BLOCKED'}:
                            parent=info[j['setCode']]
                            # A code that has not formed yet keeps its original waiting/error
                            # state. Evidence of formation protects it from another submission.
                            if parent.get('status')=='INTRODUCED' or child_codes(parent):
                                self.store.change(j['id'],'CHECK_REQUIRED',str(e)+'\nВ ЧЗ есть признаки сформированного набора; повторная отправка запрещена.')
                        else:
                            self.store.change(j['id'],'UNKNOWN',str(e)+'\nНе отправляйте повторно. Проверьте ЛК ЧЗ.')
                    else:
                        self.store.change(j['id'],'VERIFIED','Восстановлено по ЧЗ: владелец, статус и полный состав совпали. ID документа не восстановлен.')
                continue
            status,detail=document_status(api.document_info(doc))
            if status=='CHECKED_OK':
                try: info=api.codes([j['setCode'] for j in group])
                except ApiError as e:
                    if e.http_status in {401,403}: raise
                    self.store.change_many(group,'CHECK_REQUIRED','Документ обработан, но '+str(e));raise
                for j in group:
                    try: verify_set(j,info)
                    except (ValidationError,ApiError) as e:
                        self.store.change(j['id'],'CHECK_REQUIRED','Документ обработан, но '+str(e))
                    else:
                        self.store.change(j['id'],'VERIFIED','Документ обработан, владелец и полный состав проверены.')
            elif status in {'CHECKED_NOT_OK','PARSE_ERROR','PROCESSING_ERROR','CANCELLED'}:
                self.store.change_many(group,'REJECTED',status+': '+detail)
            elif status=='UNRECOGNIZED':
                self.store.change_many(group,'CHECK_REQUIRED','Неизвестный формат статуса документа: '+detail)
            else:
                self.store.change_many(group,'PROCESSING',status+': '+detail)
        return self.store.get_many(idents)
    def refresh(self,ident: str,api: TrueApi):
        return self.refresh_many([ident],api)[0]
