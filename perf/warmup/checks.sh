# warmup.sh가 source한다. 대상을 만든 직후 공개 조회 API로 정상인지 본다. 하나라도 틀리면 워밍업을 건너뛴다.
# 형식: "이름|경로|조건식(python, 응답 JSON은 d)|auth". auth가 1이면 워밍업 계정 토큰을 붙인다.
# create-targets.sql을 고치면 같이 고친다.
CHECKS=(
  "drop|/api/drops/$DROP_ID|d.get('saleStatus') == 'ON_SALE'|0"
  "fanmeeting|/api/fan-meetings/$FM_EVENT_ID|d.get('status') == 'OPEN'|0"
  "auction|/api/auctions/$AUCTION_ID|d.get('status') == 'OPEN' and d.get('minimumBidAmount') == 10000|0"
  "seats|/api/performances/$PERFORMANCE_ID/seats|isinstance(d, list) and sum(1 for s in d if s.get('status') == 'AVAILABLE') >= 500|1"
)
