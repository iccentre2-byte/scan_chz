"""Loopback integration tests, real HTTP/TLS and SQLite, NO connection to CHZ."""
import http.client
import json
from pathlib import Path
import socket
import ssl
import sys
import tempfile
import threading
import unittest
from unittest.mock import patch
sys.path.insert(0,str(Path(__file__).resolve().parents[1]/'companion_pc'))
from server import Server,Handler,State,is_lan_v4,backup_existing_queue
from transport import setup
from test_core import job

class HttpTests(unittest.TestCase):
    def setUp(self):
        self.tmp=tempfile.TemporaryDirectory();d=Path(self.tmp.name);self.config=setup(d)
        self.state=State(d,self.config,'192.168.1.10')
        self.admin=Server(('127.0.0.1',0),Handler);self.admin.state=self.state;self.admin.lane='admin'
        self.lan=Server(('127.0.0.1',0),Handler);self.lan.state=self.state;self.lan.lane='lan'
        self.lan.tls_context=self.config['sslContext']
        self.config['adminPort']=self.admin.server_port;self.config['lanPort']=self.lan.server_port
        for s in (self.admin,self.lan):threading.Thread(target=s.serve_forever,daemon=True).start()
    def tearDown(self):
        for s in (self.admin,self.lan):s.shutdown();s.server_close()
        self.state.worker.shutdown(wait=True);self.tmp.cleanup()
    def request(self,lan,path,body=None,auth=True,extra=None):
        s=self.lan if lan else self.admin
        if lan:
            ctx=ssl.create_default_context(cafile=str(Path(self.tmp.name)/'tls.crt'))
            c=http.client.HTTPSConnection('127.0.0.1',s.server_port,context=ctx,timeout=3)
        else:c=http.client.HTTPConnection('127.0.0.1',s.server_port,timeout=3)
        headers={'Content-Type':'application/json'}
        if auth:headers.update({'Authorization':'Bearer '+self.config['deviceKey']} if lan else {'X-Admin-Key':self.state.admin_key})
        if extra:headers.update(extra)
        c.request('GET' if body is None else 'POST',path,body=None if body is None else json.dumps(body),headers=headers)
        r=c.getresponse();data=r.read();status=r.status;c.close();return status,data
    def test_tls_inbox_accepts_but_never_signs(self):
        j=job()
        with patch('server.WindowsSigner') as signer,patch('server.TrueApi') as api:
            code,raw=self.request(True,'/v1/jobs',j)
            self.assertEqual(code,200);self.assertEqual(json.loads(raw)['status'],'WAITING_SIGNATURE')
            signer.assert_not_called();api.assert_not_called()
    def test_unauthorized_inbox(self):
        self.assertEqual(self.request(True,'/v1/jobs',job(),False)[0],401);self.assertEqual(self.state.store.all(),[])
    def test_box_relabel_requires_local_operator_confirmation(self):
        original=job()
        row=self.state.store.enqueue(original)
        new=original['setCode'][:18]+'0000000000999'
        request={'id':row['id'],'hash':row['payloadHash'],'new':new,'confirmed':True}
        self.assertEqual(self.request(True,'/api/replace-box',request)[0],404)
        self.assertEqual(self.request(False,'/api/replace-box',dict(request,confirmed=False))[0],400)
        status,response=self.request(False,'/api/replace-box',request)
        self.assertEqual(status,200)
        self.assertEqual(json.loads(response)['job']['children'],original['children'])
        self.assertEqual(self.state.store.get(row['id'])['status'],'CANCELLED_LOCAL')
    def test_terminal_relabel_is_durable_and_has_no_signing_access(self):
        original=job();self.state.store.enqueue(original)
        self.state.store.change(original['id'],'VERIFIED')
        old=original['setCode'];new=old[:18]+'0000000000501'
        payload={'id':original['id'],'old':old,'new':new+'\x1d93DATA'}
        with patch('server.WindowsSigner') as signer,patch('server.TrueApi') as api:
            self.assertEqual(self.request(True,'/v1/relabels',payload,auth=False)[0],401)
            for _ in range(2):
                status,raw=self.request(True,'/v1/relabels',payload)
                self.assertEqual((status,json.loads(raw)),(200,{'jobId':original['id'],'oldCode':old,'newCode':new}))
            self.assertEqual(self.request(True,'/v1/relabels',dict(payload,new=old[:18]+'0000000000502'))[0],400)
            status,raw=self.request(True,'/v1/relabels/lookup',{'old':old})
            self.assertEqual(status,200)
            self.assertEqual(json.loads(raw)['requests'][0]['newCode'],new)
            self.assertFalse(json.loads(raw)['requests'][0]['started'])
            self.assertEqual(self.request(True,'/api/process-relabel',dict(payload,confirmed=True))[0],404)
            self.assertEqual(self.request(False,'/api/process-relabel',dict(payload,confirmed=False))[0],400)
            signer.assert_not_called();api.assert_not_called()
        self.assertEqual(self.request(False,'/api/cancel-relabel',{'id':original['id'],'confirmed':True})[0],200)
        self.assertIsNone(self.state.store.relabel_request(original['id']))
    def test_full_codes_upload_export_and_retry_do_not_change_the_set_document(self):
        j=job()
        first=j['children'][0]
        box_full=j['setCode']+'\x1d93A+/='
        pack_full=first+'\x1d91ABCD\x1d92'+('test+/AB'*5)+'xy=='
        source=dict(j,fullCodes=[box_full,pack_full])
        query={'ids':[j['id']]}
        self.assertEqual(self.request(True,'/v1/jobs/full-codes',source)[0],404)
        self.assertEqual(self.state.store.all(),[])
        self.assertEqual(self.request(True,'/v1/jobs',dict(j,fullCodes=[first]))[0],400)
        status,reply=self.request(True,'/v1/jobs',source)
        self.assertEqual(status,200)
        self.assertEqual(json.loads(reply)['fullCodesAccepted'],2)
        self.assertNotIn('fullCodes',json.loads(reply))
        row=self.state.store.get(j['id'])
        self.assertEqual(row['children'],j['children'])
        self.assertEqual(self.request(True,'/v1/jobs/full-codes',source)[0],200)
        self.assertEqual(self.state.store.get(j['id'])['payloadHash'],row['payloadHash'])
        self.state.store.change(j['id'],'BLOCKED',problem_codes=[first,j['children'][1]])
        self.assertEqual(self.request(False,'/api/jobs/export-full-problems',query,False)[0],401)
        self.assertEqual(self.request(True,'/api/jobs/export-full-problems',query)[0],404)
        status,reply=self.request(False,'/api/jobs/export-full-problems',query)
        self.assertEqual((status,json.loads(reply)),(200,{'codes':[pack_full],'missing':1}))
        status,reply=self.request(False,'/api/jobs/export-full-codes',query)
        self.assertEqual((status,json.loads(reply)),(200,{'codes':[box_full,pack_full],'missing':5}))
        self.assertNotIn('fullCodes',json.loads(self.request(False,'/api/state')[1])['jobs'][0])
    def test_lan_has_no_signing_endpoint(self):
        self.assertEqual(self.request(True,'/api/submit',{'confirmed':True})[0],404)
        self.assertEqual(self.request(True,'/api/certificates',{})[0],404)
        self.assertEqual(self.request(True,'/api/login-check',{'confirmed':True})[0],404)
        self.assertEqual(self.request(True,'/api/transfer-box',{'confirmed':True})[0],404)
    def test_admin_requires_secret(self):
        self.assertEqual(self.request(False,'/api/state',auth=False)[0],401)
    def test_catalog_is_shared_only_by_authenticated_clients(self):
        import uuid
        entry=dict(job(),status='LOCAL_READY')
        part=dict(device=str(uuid.uuid4()),label='ТСД',snapshot=str(uuid.uuid4()),part=0,last=True,items=[entry])
        self.assertEqual(self.request(True,'/v1/catalog/publish',part,False)[0],401)
        self.assertEqual(self.request(True,'/v1/catalog/publish',part)[0],200)
        self.assertEqual(self.request(True,'/v1/catalog/read',{},False)[0],401)
        self.assertEqual(self.request(False,'/api/catalog/read',{},False)[0],401)
        for lan,path in ((True,'/v1/catalog/read'),(False,'/api/catalog/read')):
            code,raw=self.request(lan,path,{'codes':[entry['children'][0]]})
            self.assertEqual(code,200)
            self.assertEqual(json.loads(raw)['items'][0]['setCode'],entry['setCode'])
        self.assertEqual(self.state.store.all(),[])
    def test_admin_rejects_cross_origin(self):
        self.assertEqual(self.request(False,'/api/state',extra={'Origin':'https://evil.example'})[0],403)
    def test_admin_dns_rebinding_blocked(self):
        self.assertEqual(self.request(False,'/api/state',extra={'Host':'evil.example'})[0],403)
    def test_admin_requires_explicit_confirmation(self):
        self.assertEqual(self.request(False,'/api/submit',{'confirmed':False})[0],400)
        with patch('server.WindowsSigner') as signer,patch('server.TrueApi') as api:
            self.assertEqual(self.request(False,'/api/login-check',{'confirmed':False})[0],400)
            self.assertEqual(self.request(False,'/api/transfer-box',{'confirmed':False})[0],400)
            signer.assert_not_called();api.assert_not_called()
    def test_cached_state_explains_missing_session_without_authenticating(self):
        self.state.store.enqueue(job())
        with patch('server.WindowsSigner') as signer,patch('server.TrueApi') as api:
            code,raw=self.request(False,'/api/state');self.assertEqual(code,200)
            sync=json.loads(raw)['syncGroups'][0]
            self.assertEqual(sync['pending'],1);self.assertEqual(sync['session'],'missing')
            self.assertTrue(sync['requiresLogin']);signer.assert_not_called();api.assert_not_called()
    def test_qr_and_pairing_persist(self):
        status,raw=self.request(False,'/api/connection');self.assertEqual(status,200);pair=json.loads(raw)
        self.assertTrue(pair['pairing'].startswith('CZPAIR1:'));self.assertEqual(len(pair['certificateSha256']),64)
        c2=setup(Path(self.tmp.name));self.assertEqual(c2['deviceKey'],self.config['deviceKey']);self.assertEqual(c2['certificateSha256'],self.config['certificateSha256'])
        code,svg=self.request(False,'/api/pair.svg');self.assertEqual(code,200);self.assertIn(b'<svg',svg)
    def test_idle_tls_peer_cannot_block_other_tsd_connections(self):
        idle=socket.create_connection(self.lan.server_address,timeout=3)
        try:self.assertEqual(self.request(True,'/v1/ping')[0],200)
        finally:idle.close()
    def test_multiple_lan_reads_have_complete_lengths_and_explicit_close(self):
        for _ in range(3):
            ctx=ssl.create_default_context(cafile=str(Path(self.tmp.name)/'tls.crt'))
            c=http.client.HTTPSConnection('127.0.0.1',self.lan.server_port,context=ctx,timeout=3)
            c.request('GET','/v1/ping',headers={'Authorization':'Bearer '+self.config['deviceKey']})
            r=c.getresponse();raw=r.read()
            self.assertEqual(r.status,200);self.assertEqual(r.getheader('Connection'),'close')
            self.assertEqual(int(r.getheader('Content-Length')),len(raw));self.assertIn('version',json.loads(raw));c.close()
    def test_missing_job_has_explicit_not_found_response(self):
        import uuid
        self.assertEqual(self.request(True,'/v1/jobs/'+str(uuid.uuid4()))[0],404)
    def test_startup_backup_does_not_mutate_submitting_jobs(self):
        import sqlite3
        j=self.state.store.enqueue(job());self.state.store.change(j['id'],'SUBMITTING')
        backup=backup_existing_queue(Path(self.tmp.name))
        from contextlib import closing
        with closing(sqlite3.connect(backup)) as c:
            self.assertEqual(c.execute('SELECT state FROM jobs').fetchone()[0],'SUBMITTING')
        self.assertEqual(self.state.store.get(j['id'])['status'],'SUBMITTING')
    def test_upload_idempotency_over_tls(self):
        j=job();self.request(True,'/v1/jobs',j);self.request(True,'/v1/jobs',j)
        self.assertEqual(len(self.state.store.all()),1)
        self.assertEqual(self.request(True,'/v1/jobs/'+j['id'])[0],200)
    def test_lan_addresses(self):
        for ip in ('192.168.0.1','172.16.0.1','10.0.0.1'):self.assertTrue(is_lan_v4(ip))
        for ip in ('127.0.0.1','0.0.0.0','203.0.113.1','8.8.8.8','::1','169.254.1.1'):self.assertFalse(is_lan_v4(ip))

if __name__=='__main__':unittest.main()
