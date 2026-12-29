"""Read-only synthetic regression tests for per-code diagnostics and local correction."""
import tempfile, unittest
from pathlib import Path
from unittest.mock import patch
from types import SimpleNamespace
from test_core import job, cis, infos, FakeSigner
from test_batch import pair, BatchApi
from core import Store, Engine, TrueApi, ValidationError, ApiError
from server import State

class DiagnosticTests(unittest.TestCase):
    def test_actual_status_errors_are_all_reported(self):
        with tempfile.TemporaryDirectory() as tmp:
            store=Store(Path(tmp)/'queue.sqlite3')
            jobs=pair();rows=[store.enqueue(j) for j in jobs]
            api=BatchApi(jobs,store)
            api.info[jobs[1]['children'][0]]['status']='RETIRED'
            api.info[jobs[1]['children'][1]]['parentCis']='other-set'
            failed=Engine(store).check_unsent([j['id'] for j in rows],api)
            self.assertEqual(len(failed),1)
            self.assertEqual(len(failed[0]['errors']),2)
            self.assertEqual(store.get(rows[0]['id'])['status'],'WAITING_SIGNATURE')
            self.assertIn('RETIRED',store.get(rows[1]['id'])['detail'])
            self.assertIn('other-set',store.get(rows[1]['id'])['detail'])
            self.assertEqual(api.sent,[])
    def test_api_preserves_per_code_errors_and_missing(self):
        j=job();a,b,c=j['children'][:3]
        api=TrueApi('sandbox')
        with patch.object(api,'call',return_value=[{'requestedCis':a,'cisInfo':{'cis':a,'status':'RETIRED'}},{'requestedCis':b,'errorCode':404,'errorMessage':'not found'}]) as call:
            records=api.inspect_codes([a,b,c])
            self.assertEqual(records[a]['info']['status'],'RETIRED')
            self.assertIn('not found',records[b]['error'])
            self.assertIn('не вернул',records[c]['error'])
            self.assertTrue(call.call_args.args[1].startswith('/cises/info?'))
    def test_saved_problem_codes_survive_long_diagnostics_and_reopen(self):
        with tempfile.TemporaryDirectory() as tmp:
            path=Path(tmp)/'queue.sqlite3'
            store=Store(path)
            j=job()
            gtin=j['children'][0][2:16]
            j['children']=[cis(gtin,i) for i in range(500)]
            j['template']['expected']={gtin:len(j['children'])}
            row=store.enqueue(j)
            first,last=j['children'][0],j['children'][-1]
            store.change(row['id'],'BLOCKED',f"КИН {j['setCode']} · ошибка\nКИЗ {first} · выбыл\nКИЗ {first} · указан агрегат")
            self.assertEqual(store.all(include_problem_codes=True)[0]['problemCodes'],[first])
            records=infos(j)
            records[j['setCode']]['status']='RETIRED'
            for code in j['children']: records[code]['status']='RETIRED'
            Engine(store).check_unsent([row['id']],SimpleNamespace(codes=lambda codes: records))
            saved=Store(path).all(include_problem_codes=True)[0]
            self.assertNotIn(last,saved['detail'])
            self.assertEqual(saved['problemCodes'],j['children'])
            Store(path).cancel_unsent(row['id'],row['payloadHash'])
            self.assertNotIn('problemCodes',Store(path).all(include_problem_codes=True)[0])
    def test_replacement_atomic_keeps_original_and_reservations(self):
        with tempfile.TemporaryDirectory() as tmp:
            store=Store(Path(tmp)/'queue.sqlite3')
            j=job();r=store.enqueue(j);store.change(r['id'],'BLOCKED')
            old=j['children'][0];new=cis(old[2:16],9001)
            with self.assertRaises(ValidationError):
                store.replace_child(r['id'],r['payloadHash'],old,j['children'][1])
            self.assertEqual(store.get(r['id'])['status'],'BLOCKED')
            fixed=store.replace_child(r['id'],r['payloadHash'],old,new)
            self.assertEqual(store.get(r['id'])['status'],'CANCELLED_LOCAL')
            self.assertEqual(fixed['status'],'WAITING_SIGNATURE')
            self.assertEqual(fixed['setCode'],j['setCode'])
            self.assertIn(new,fixed['children']);self.assertNotIn(old,fixed['children'])
            with store.connect() as c:
                self.assertIsNone(c.execute('SELECT job_id FROM reservations WHERE code=?',(old,)).fetchone())
                self.assertEqual(c.execute('SELECT job_id FROM reservations WHERE code=?',(new,)).fetchone()[0],fixed['id'])
    def test_arbitrary_code_check_never_submits_or_changes_queue(self):
        with tempfile.TemporaryDirectory() as tmp:
            state=State(Path(tmp),{'deviceKey':'secret'},'192.168.1.10')
            j=state.store.enqueue(job());code=j['children'][0]
            fake=TrueApi(j['environment'],'demo-token')
            with patch.object(fake,'authenticate'),patch.object(fake,'call',return_value=[{'requestedCis':code,'cisInfo':{'cis':code,'status':'RETIRED','ownerInn':'supplier','parentCis':'other'}}]) as call,patch('server.TrueApi',return_value=fake),patch('server.WindowsSigner',return_value=SimpleNamespace(thumbprint='A'*40)),patch.object(state.worker,'submit',side_effect=lambda fn,*args:fn(*args)):
                op=state.schedule('code-check',{'confirmed':True,'thumbprint':'A'*40,'group':{k:j[k] for k in ('inn','environment','pg')},'codes':[code]})
                result=state.public_operations()[op['operationId']]
                self.assertEqual(result['state'],'DONE')
                self.assertEqual(result['results'][0]['status'],'RETIRED')
                self.assertTrue(result['results'][0]['problemKiz'])
                self.assertEqual(result['results'][0]['matches'][0]['setCode'],j['setCode'])
                self.assertEqual(state.store.get(j['id']),j)
                self.assertEqual(call.call_count,1)
                self.assertTrue(call.call_args.args[1].startswith('/cises/info?'))
            state.worker.shutdown()

    def test_relabel_box_preserves_composition_and_full_codes_and_refuses_submitted_set(self):
        with tempfile.TemporaryDirectory() as tmp:
            store = Store(Path(tmp) / 'queue.sqlite3')
            original, other = pair()
            box = original['setCode']
            pack_full = original['children'][0] + '\x1d93P+/='
            row = store.enqueue(dict(original, fullCodes=[box + '\x1d93A+/=', pack_full]))
            store.enqueue(other)
            for invalid in (box, other['setCode'], original['children'][0]):
                with self.assertRaises(ValidationError):
                    store.replace_box(row['id'], row['payloadHash'], invalid)
                self.assertEqual(store.get(row['id'])['status'], 'WAITING_SIGNATURE')

            new = cis(box[2:16], 909)
            new_full = new + '\x1d93B+/='
            fixed = store.replace_box(row['id'], row['payloadHash'], ']d2' + new_full)
            self.assertEqual(fixed['setCode'], new)
            self.assertEqual(fixed['children'], original['children'])
            self.assertEqual(store.get(row['id'])['status'], 'CANCELLED_LOCAL')
            self.assertEqual(store.export_full_codes([fixed['id']])['codes'], [new_full, pack_full])
            store.change(fixed['id'], 'SUBMITTED', document_id='fixture-document')
            with self.assertRaises(ValidationError):
                store.replace_box(fixed['id'], fixed['payloadHash'], cis(box[2:16], 910))
