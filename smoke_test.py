#!/usr/bin/env python3
"""Independent smoke checks for exercises 01–05. Requires Java 21, free lab ports.
Run at the repository root: python3 smoke_test.py
"""
import contextlib, http.client, json, os, re, socket, subprocess, tempfile, time
from pathlib import Path
ROOT = Path(__file__).resolve().parent / 'Assignment-1'

def req(port, path, method='GET', body=None, headers=None):
    conn=http.client.HTTPConnection('localhost',port,timeout=12)
    try:
        h={'Content-Type':'application/json',**(headers or {})}
        conn.request(method,path,body=json.dumps(body) if body is not None else None,headers=h)
        r=conn.getresponse();return r.status,dict(r.getheaders()),r.read().decode()
    finally: conn.close()

@contextlib.contextmanager
def server(folder, cls, port, *args):
    with tempfile.TemporaryDirectory() as build, tempfile.TemporaryFile(mode='w+') as log:
        subprocess.run(['javac','-d',build,str(ROOT/folder/(cls+'.java'))],check=True)
        proc=subprocess.Popen(['java','-cp',build,cls,*args],stdout=log,stderr=log)
        try:
            for _ in range(100):
                if proc.poll() is not None: raise RuntimeError('Server exited')
                try:
                    with socket.create_connection(('localhost',port),timeout=.2): break
                except OSError: time.sleep(.1)
            else: raise RuntimeError('Server did not start')
            yield
        except Exception:
            log.seek(0); print(log.read()); raise
        finally:
            proc.terminate()
            try: proc.wait(timeout=3)
            except subprocess.TimeoutExpired: proc.kill();proc.wait()

with server('01-rest','OrderApi',8081):
    body={'customerId':'smoke','items':[{'itemId':'masala-dosa','qty':2}]}
    s,h,b=req(8081,'/orders','POST',body,{'Idempotency-Key':'test'}); assert s==201 and json.loads(b)['total']==258
    oid=json.loads(b)['id']; assert req(8081,'/orders','POST',body,{'Idempotency-Key':'test'})[0]==200
    assert req(8081,'/orders/'+oid)[0]==200
    assert req(8081,'/orders?limit=500')[0]==400
    assert req(8081,'/orders/'+oid,'PATCH',{'status':'CANCELLED'})[0]==200
    assert req(8081,'/orders/'+oid,'PATCH',{'status':'CANCELLED'})[0]==409
    print('PASS REST creation, replay, pagination validation, cancel')
with server('02-polling','TrackingServer',8082):
    s,_,b=req(8082,'/orders','POST',{'stepMs':1200}); assert s==201
    oid=json.loads(b)['orderId']; path='/orders/'+oid+'/status'
    assert req(8082,path+'?sinceVersion=0')[0]==200
    assert req(8082,path+'?sinceVersion=1&timeoutMs=100')[0]==204
    assert req(8082,path+'?sinceVersion=1&timeoutMs=4000')[0]==200
    print('PASS short/long polling and timeout')
with server('03-sse','SseServer',8083):
    s,_,b=req(8083,'/orders','POST',{'stepMs':150}); assert s==201
    path='/orders/'+json.loads(b)['orderId']+'/events'
    s,h,b=req(8083,path); assert s==200 and 'DELIVERED' in b and len(re.findall(r'^id: ',b,re.M))==5
    s,_,b=req(8083,path,headers={'Last-Event-ID':'3'});assert s==200 and 'id: 4' in b and 'id: 3' not in b
    assert req(8083,path,headers={'Last-Event-ID':'5'})[0]==204
    print('PASS SSE framing, replay, completed stream')
with server('04-websockets','ChatServer',8084):
    assert req(8084,'/')[0]==200
    with socket.create_connection(('localhost',8084),timeout=3) as s:
        s.sendall(b'GET /chat?order=test&user=Asha HTTP/1.1\r\nHost: localhost\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n')
        f=s.makefile('rb');status=f.readline(); assert b'101' in status
        headers={}
        for line in f:
            if line==b'\r\n':break
            k,v=line.split(b':',1);headers[k.lower()]=v.strip()
        assert headers[b'sec-websocket-accept']==b's3pPLMBiTxaQ9kYGzzhZRbK+xOo='
        def readframe():
            h=f.read(2);n=h[1]&127
            if n==126:n=int.from_bytes(f.read(2),'big')
            elif n==127:n=int.from_bytes(f.read(8),'big')
            return json.loads(f.read(n))
        assert readframe()['type']=='system'
        payload=b'{"type":"message","text":"hello"}';mask=b'abcd'
        s.sendall(bytes([0x81,0x80|len(payload)])+mask+bytes(v^mask[i%4] for i,v in enumerate(payload)))
        assert readframe()['text']=='hello'
        f.close()
    print('PASS WebSocket upgrade, join and chat echo')
with server('05-webhooks','PayGateway',8091,'--duplicate'):
    with server('05-webhooks','MerchantApp',8092):
        s,_,b=req(8092,'/orders','POST',{'amount':499});assert s==201
        oid=json.loads(b)['orderId']
        for _ in range(50):
            if json.loads(req(8092,'/orders/'+oid)[2])['status']=='PAID':break
            time.sleep(.1)
        else:raise AssertionError('payment did not settle')
        assert req(8092,'/webhooks/quickpay','POST',{'id':'fake'})[0]==401
        for _ in range(20):
            if json.loads(req(8092,'/stats')[2])['duplicatesIgnored']>=1:break
            time.sleep(.1)
        else:raise AssertionError('duplicate was not recorded')
        print('PASS webhook settlement, signature rejection and duplicate handling')
print('All five Java-only API smoke sections passed.')
