import http.server, json, os, re, subprocess, threading
from pathlib import Path
from urllib.parse import urlsplit
# checkout 도착률 모드와 여러 회차 분산(PERFORMANCE_IDS)을 모의 서버로 확인한다. 저장소 루트에서 실행한다.
root=Path.cwd(); out=root/'.ai-output/ticketing-k6'; out.mkdir(parents=True,exist_ok=True)
csv=out/'checkout-arrival-users.csv'; csv.write_text('user_id,access_token\n'+''.join(f'{n},token{n}\n' for n in range(1,11)))
SEATS=3
class Handler(http.server.BaseHTTPRequestHandler):
 def reply(self,status,body):
  data=json.dumps(body).encode() if not isinstance(body,bytes) else body
  self.send_response(status); self.send_header('Content-Type','application/json'); self.send_header('Content-Length',str(len(data))); self.end_headers(); self.wfile.write(data)
 def do_GET(self):
  path=urlsplit(self.path).path
  if path=='/actuator/prometheus': return self.reply(200,b'mock_metric 1\n')
  if path.endswith('/booking-availability'): return self.reply(200,{'maximum':4,'confirmed':0,'reserved':0,'remaining':4,'activeReservation':None})
  p=int(re.match(r'/api/performances/(\d+)/seats',path).group(1))
  self.reply(200,[{'seatId':p*100+i,'status':'AVAILABLE'} for i in range(1,SEATS+1)])
 def do_POST(self):
  path=urlsplit(self.path).path; length=int(self.headers.get('Content-Length') or 0)
  body=json.loads(self.rfile.read(length) or b'null') if length else None
  with self.server.lock:
   if path=='/api/ticket-reservations':
    self.server.n+=1; rid=self.server.n
    self.server.holds.append((body['performanceId'],tuple(body['seatIds']),self.headers.get('Authorization')))
    return self.reply(201,{'reservationId':rid})
   if path.endswith('/checkout'):
    rid=int(path.split('/')[-2]); return self.reply(200,{'reservationId':rid,'orderId':rid,'totalAmount':1000,'paymentExpiresAt':'2026-11-29T00:05:00Z'})
   if path=='/api/payments':
    return self.reply(201,{'paymentId':body['payableId'],'status':'READY','created':True,'amount':1000})
  self.reply(404,{'code':'NOT_FOUND'})
 def log_message(self,*args): pass
class Server(http.server.ThreadingHTTPServer): request_queue_size=64
srv=Server(('127.0.0.1',0),Handler); srv.lock=threading.Lock()
threading.Thread(target=srv.serve_forever,daemon=True).start()
def run(users,rate,seconds,ids,primary='1'):
 # rate=0이면 기존 동시 진입 checkout(shared-iterations)이다.
 srv.n=0; srv.holds=[]
 summary=out/f'checkout-arrival-{users}-{ids}.json'
 if summary.exists(): summary.unlink()
 env=os.environ.copy(); env.update(BASE_URL='http://perf-app:8080',MANAGEMENT_URL='http://perf-app:8080',PERFORMANCE_ID=primary,PERFORMANCE_IDS=ids,
  USERS_CSV=str(csv),PARTICIPANTS=str(users),VUS=str(users),ARRIVAL_RATE=str(rate),ARRIVAL_SECONDS=str(seconds),CHECKOUT_PAGE_ENTRY='1',RUN_ID='verify',
  SUMMARY_PATH=str(summary),K6_WEB_DASHBOARD='false',HTTP_PROXY=f'http://127.0.0.1:{srv.server_port}',HTTPS_PROXY=f'http://127.0.0.1:{srv.server_port}',NO_PROXY='')
 r=subprocess.run(['k6','run','--quiet',str(root/'perf/scenarios/ticketing/checkout.js')],env=env,capture_output=True,text=True,timeout=60)
 return r,(json.loads(summary.read_text())['metrics'] if summary.exists() else None)
try:
 # 6명이 초당 3명씩 2초 동안 도착하고 회차 1·2에 번갈아 나뉜다.
 r,m=run(6,3,2,'1,2')
 assert r.returncode==0,r.stderr[-800:]
 assert m['ticket_outcomes{outcome:prepared}']['values']['count']==6
 # 못 보낸 반복이 있으면 지표가 생긴다.
 assert m.get('dropped_iterations',{'values':{'count':0}})['values']['count']==0
 assert 'ticket_arrival_lag' in m
 holds=srv.holds
 assert len(holds)==6 and len({h[2] for h in holds})==6, holds
 assert len({(h[0],h[1]) for h in holds})==6, holds  # 회차·좌석이 겹치지 않는다
 assert sorted(h[0] for h in holds)==[1,1,1,2,2,2], holds
 assert all(seat[0]//100==perf for perf,seat,_ in holds), holds  # 그 회차의 좌석을 쓴다
 print('checkout arrival 2 performances: pass')
 # 회차마다 필요한 좌석(ceil(8/2)=4)이 빈 좌석(3)보다 많으면 준비 단계에서 실패한다.
 r,_=run(8,4,2,'1,2')
 assert r.returncode!=0 and 'not enough available seats in performance' in (r.stdout+r.stderr), (r.returncode,r.stderr[-500:])
 assert srv.holds==[]
 print('not enough seats per performance: fail as expected')
 # PERFORMANCE_IDS에 PERFORMANCE_ID가 없으면 시작하지 않는다.
 r,_=run(6,3,2,'2,3')
 assert r.returncode!=0 and 'PERFORMANCE_IDS must include PERFORMANCE_ID' in (r.stdout+r.stderr), r.stderr[-500:]
 print('primary not in list: fail as expected')
 # 한 회차(기존 방식)도 도착률로 돈다.
 r,m=run(3,3,1,'1')
 assert r.returncode==0 and m['ticket_outcomes{outcome:prepared}']['values']['count']==3, r.stderr[-800:]
 assert {h[0] for h in srv.holds}=={1}
 print('checkout arrival 1 performance: pass')
 # 도착률 없이(기존 동시 진입) 한 회차도 그대로 돈다.
 r,m=run(3,0,0,'')
 assert r.returncode==0 and m['ticket_outcomes{outcome:prepared}']['values']['count']==3, r.stderr[-800:]
 assert sorted(h[1] for h in srv.holds)==[(101,),(102,),(103,)], srv.holds
 print('checkout simultaneous: pass')
finally:
 srv.shutdown()
