import http.server, json, os, re, subprocess, threading
from pathlib import Path
from urllib.parse import urlsplit
# queue 시나리오(대기열 → 입장권 → 좌석 화면 → 선점 → checkout)를 모의 서버로 확인한다. 저장소 루트에서 실행한다.
root=Path.cwd(); out=root/'.ai-output/ticketing-k6'; out.mkdir(parents=True,exist_ok=True)
csv=out/'queue-users.csv'; csv.write_text('user_id,access_token\n'+''.join(f'{n},token{n}\n' for n in range(1,11)))
SEATS=[1,2,3]
class Handler(http.server.BaseHTTPRequestHandler):
 def reply(self,status,body):
  data=json.dumps(body).encode() if not isinstance(body,bytes) else body
  self.send_response(status); self.send_header('Content-Type','application/json'); self.send_header('Content-Length',str(len(data))); self.end_headers(); self.wfile.write(data)
 def user(self): return self.headers.get('Authorization','').replace('Bearer token','')
 def passed(self): return self.headers.get('Queue-Pass','')==f'pass-{self.user()}'
 def do_GET(self):
  path=urlsplit(self.path).path; srv=self.server
  if path=='/actuator/prometheus': return self.reply(200,b'mock_metric 1\n')
  if path.endswith('/queue/status'):
   if not srv.enabled: return self.reply(404,{'code':'NOT_FOUND'})
   with srv.lock:
    srv.polls+=1; u=self.user(); ticket=self.headers.get('Queue-Ticket','')
    if not ticket.startswith(f't-{u}-'): return self.reply(400,{'code':'TICKET_QUEUE_TICKET_INVALID'})
    if u=='4' and not srv.reentered:
     srv.reentered=True; return self.reply(409,{'code':'TICKET_QUEUE_REENTRY_REQUIRED'})
   return self.reply(200,{'status':'ADMITTED','pass':f'pass-{u}','passExpiresAt':'2026-12-01T00:15:00Z'})
  with srv.lock: srv.page.append((path,self.passed()))
  if not self.passed(): return self.reply(403,{'code':'TICKET_QUEUE_ADMISSION_REQUIRED'})
  if path.endswith('/booking-availability'): return self.reply(200,{'maximum':4,'confirmed':0,'reserved':0,'remaining':4,'activeReservation':None})
  self.reply(200,[{'seatId':s,'status':'AVAILABLE'} for s in SEATS])
 def do_POST(self):
  path=urlsplit(self.path).path; srv=self.server; length=int(self.headers.get('Content-Length') or 0)
  body=json.loads(self.rfile.read(length) or b'null') if length else None
  with srv.lock:
   if path.endswith('/queue'):
    if not srv.enabled: return self.reply(404,{'code':'NOT_FOUND'})
    srv.entries+=1; u=self.user()
    # 처음 2명은 바로 입장, 나머지는 기다린다.
    if srv.entries<=2: return self.reply(200,{'status':'ADMITTED','pass':f'pass-{u}','passExpiresAt':'2026-12-01T00:15:00Z'})
    return self.reply(200,{'status':'WAITING','ticket':f't-{u}-{srv.entries}','number':srv.entries,'ahead':1,'admitAt':'2026-12-01T00:00:01Z','pollAfterMs':100})
   if path=='/api/ticket-reservations':
    srv.holds.append((body['seatIds'][0],self.passed()))
    if not self.passed(): return self.reply(403,{'code':'TICKET_QUEUE_ADMISSION_REQUIRED'})
    seat=body['seatIds'][0]
    if seat in srv.taken: return self.reply(409,{'code':'SEAT_UNAVAILABLE'})
    srv.taken.add(seat); srv.rid+=1; return self.reply(201,{'reservationId':srv.rid})
   if path.endswith('/checkout'):
    rid=int(path.split('/')[-2]); return self.reply(200,{'reservationId':rid,'orderId':rid,'totalAmount':1000,'paymentExpiresAt':'2026-12-01T00:05:00Z'})
   if path=='/api/payments': return self.reply(201,{'paymentId':body['payableId'],'status':'READY','created':True,'amount':1000})
  self.reply(404,{'code':'NOT_FOUND'})
 def log_message(self,*args): pass
class Server(http.server.ThreadingHTTPServer): request_queue_size=64
srv=Server(('127.0.0.1',0),Handler); srv.lock=threading.Lock()
threading.Thread(target=srv.serve_forever,daemon=True).start()
def run(users, enabled=True, rate=0, seconds=0, extra=None):
 srv.enabled=enabled; srv.entries=0; srv.polls=0; srv.page=[]; srv.holds=[]; srv.taken=set(); srv.rid=0; srv.reentered=False
 summary=out/f'queue-{users}-{enabled}-{rate}.json'
 if summary.exists(): summary.unlink()
 env=os.environ.copy(); env.update(BASE_URL='http://perf-app:8080',MANAGEMENT_URL='http://perf-app:8080',PERFORMANCE_ID='1',USERS_CSV=str(csv),
  PARTICIPANTS=str(users),VUS=str(users),ARRIVAL_RATE=str(rate),ARRIVAL_SECONDS=str(seconds),RUN_ID='verify',SUMMARY_PATH=str(summary),K6_WEB_DASHBOARD='false',
  HTTP_PROXY=f'http://127.0.0.1:{srv.server_port}',HTTPS_PROXY=f'http://127.0.0.1:{srv.server_port}',NO_PROXY='')
 env.update(extra or {})
 r=subprocess.run(['k6','run','--quiet',str(root/'perf/scenarios/ticketing/queue.js')],env=env,capture_output=True,text=True,timeout=90)
 if r.returncode==0:
  setup=json.loads(summary.read_text())['setup_data']
  assert 'seatIds' not in setup and setup['ids']==[1,2,3], setup
 return r,(json.loads(summary.read_text())['metrics'] if summary.exists() else None)
def c(m,name): return m[name]['values']['count'] if name in m else 0
try:
 # 사용자 5명이 함께 들어온다. 준비 요청이 1명분 진입을 더 쓴다. 좌석 3석이라 선점은 3명만 성공한다.
 r,m=run(5)
 assert r.returncode==0, r.stderr[-1000:]
 assert c(m,'ticket_queue_admitted')==5
 assert c(m,'ticket_queue_reentries')==1   # 사용자 4는 한 번 만료돼 다시 들어왔다
 assert srv.polls>=3
 assert all(ok for _,ok in srv.page), srv.page  # 좌석 화면 요청에는 모두 입장권이 붙었다
 assert all(ok for _,ok in srv.holds), srv.holds
 assert len(srv.taken)==3 and c(m,'ticket_outcomes{outcome:prepared}')==3
 assert c(m,'ticket_outcomes{outcome:hold_unavailable}')==2
 assert 'ticket_queue_admitted_offset' in m and 'ticket_queue_wait_duration' in m
 print('queue simultaneous: pass')
 # 도착률로 들어와도 같다. 선점만 하고 checkout은 하지 않는다.
 r,m=run(5,rate=5,seconds=1,extra={'QUEUE_CHECKOUT':'0','SEAT_CHECK':'light'})
 assert r.returncode==0, r.stderr[-1000:]
 assert c(m,'ticket_queue_admitted')==5 and c(m,'ticket_outcomes{outcome:created}')==3 and c(m,'ticket_outcomes{outcome:prepared}')==0
 print('queue arrival without checkout: pass')
 # 서버에서 대기열이 꺼져 있으면 준비 단계에서 실패한다.
 r,_=run(3,enabled=False)
 assert r.returncode!=0 and 'queue setup failed' in (r.stdout+r.stderr), r.stderr[-500:]
 print('queue disabled on server: fail as expected')
finally:
 srv.shutdown()
