import http.server, json, os, subprocess, threading
from pathlib import Path
from urllib.parse import urlsplit

root = Path.cwd()
out = root / '.ai-output/ticketing-retry'
out.mkdir(parents=True, exist_ok=True)
csv = out / 'users.csv'
csv.write_text('user_id,access_token\n1,test-token\n')

class Handler(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        body = b'ok' if urlsplit(self.path).path == '/actuator/prometheus' else b'[{"seatId":1,"status":"AVAILABLE"}]'
        self.send_response(200); self.end_headers(); self.wfile.write(body)
    def do_POST(self):
        body = self.rfile.read(int(self.headers['Content-Length']))
        self.server.requests.append((self.headers.get('Idempotency-Key'), body))
        status = [502, 503, 201][len(self.server.requests) - 1]
        payload = b'<html>502</html>' if status == 502 else json.dumps({'code':'SERVER_BUSY'} if status == 503 else {'reservationId': 17}).encode()
        self.send_response(status); self.end_headers(); self.wfile.write(payload)
    def log_message(self, *args): pass

server = http.server.ThreadingHTTPServer(('127.0.0.1', 0), Handler)
server.requests = []
threading.Thread(target=server.serve_forever, daemon=True).start()
env = os.environ.copy()
env.update(BASE_URL='http://perf-app:8080', MANAGEMENT_URL='http://perf-app:8080', PERF_ALLOWED_APP_HOSTS='perf-app', PERFORMANCE_ID='1', USERS_CSV=str(csv), PARTICIPANTS='1', VUS='1', RUN_ID='retrycheck', K6_WEB_DASHBOARD='false', HTTP_PROXY=f'http://127.0.0.1:{server.server_port}', HTTPS_PROXY=f'http://127.0.0.1:{server.server_port}', NO_PROXY='')
try:
    result = subprocess.run(['k6','run','--quiet',str(root/'perf/scenarios/ticketing/distributed.js')], env=env, capture_output=True, text=True, timeout=30)
    assert result.returncode == 0, result.stderr[-2000:]
    assert len(server.requests) == 3, server.requests
    assert len(set(server.requests)) == 1, server.requests
    assert all(f'\\"status\\":{status}' in result.stderr for status in (502, 503, 201)), result.stderr[-3000:]
    assert 'test-token' not in result.stderr
    print('k6: 502 → 503 → 201, identical key and body, per-attempt records: PASS')
finally:
    server.shutdown(); server.server_close()
