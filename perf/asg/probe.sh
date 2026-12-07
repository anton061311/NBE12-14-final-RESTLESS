#!/bin/bash
# 배포 중 데모 중단 재기 (#682).
#   BASE_URL=https://<데모 주소> perf/asg/probe.sh <초> <출력.tsv>
# 공개 목록 네 개(/api/drops, /api/auctions, /api/concerts, /api/fan-meetings)를 차례로 부르고 요청 사이에 0.25초 쉰다.
# 실제 간격은 응답 시간에 따라 다르다. 12-01 시험(#682)에서 평균 0.41초였다.
# 줄마다 epoch ms, 경로, HTTP 상태, 걸린 시간(초)을 남기고, 끝에 200이 아닌 수를 경로별로 찍는다. 연결 실패는 상태 000이다.
set -uo pipefail
BASE=${BASE_URL:?BASE_URL is required}; SECS=${1:?seconds}; OUT=${2:?output tsv}
PATHS=(/api/drops /api/auctions /api/concerts /api/fan-meetings)
end=$(( $(date +%s) + SECS )); i=0
: > "$OUT"
while (( $(date +%s) < end )); do
  p=${PATHS[$((i % 4))]}; i=$((i + 1))
  t=$(python3 -c 'import time;print(int(time.time()*1000))')
  r=$(curl -s -o /dev/null --max-time 5 -w '%{http_code} %{time_total}' "$BASE$p")
  echo "$t $p $r" >> "$OUT"
  sleep 0.25
done
awk '{n[$2]++; if ($3 != "200") bad[$2]++} END {for (p in n) printf "%s requests=%d non200=%d\n", p, n[p], bad[p] + 0}' "$OUT"
