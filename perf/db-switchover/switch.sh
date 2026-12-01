#!/usr/bin/env bash
# DB 복제본 전환 (#696). 쓰기를 받는 DB(SRC)에서 따라오는 복제본(DST)으로 DB VIP와 쓰기를 넘긴다.
#   LOG=<경로> bash switch.sh <SRC 인스턴스 ID> <DST 인스턴스 ID> [--dry-run]
# 순서: 사전 확인 -> SRC super_read_only -> VIP 이동 시작(백그라운드, AWS 재할당과 두 OS 작업 동시, #718)
#       -> 앱 연결 끊기 -> DST가 SRC GTID까지 따라옴 확인 -> DST 복제 중지 -> VIP 이동 완료 확인 -> DST 쓰기 열기
#       -> SRC를 DST의 복제본으로 돌림.
# 불변식: 두 DB가 동시에 쓰기를 받지 않는다(DST 쓰기는 SRC가 읽기 전용이 되고 GTID가 같아진 뒤에만 연다).
#         커밋된 쓰기를 잃지 않는다(GTID 같음 확인 실패면 VIP를 옮기지 않고 SRC 쓰기를 다시 연다).
# 중단 절차: DST 쓰기를 열기 전 실패는 VIP를 SRC로 되돌리고 SRC 쓰기를 다시 열고 DST 복제를 다시 붙인다.
#           VIP 되돌리기나 DST 쓰기 열기가 실패하면 두 DB 모두 쓰기를 닫은 채 멈춘다(사람이 판단).
set -uo pipefail
cd "$(dirname "$0")" || exit 1; source ./dbsw-lib.sh
SRC=${1:?SRC id}; DST=${2:?DST id}; DRY=${3:-}
GTID_WAIT=${GTID_WAIT:-10}
SRC_ENI=$(eni_of $SRC); DST_ENI=$(eni_of $DST); SRC_IP=$(priv_of $SRC); DST_IP=$(priv_of $DST)
prime_pub $SRC; prime_pub $DST
log "switch start SRC=$SRC($SRC_IP,$SRC_ENI) DST=$DST($DST_IP,$DST_ENI) VIP=$VIP"

# 0. 사전 확인 (읽기만)
[[ $(vip_owner_eni) == "$SRC_ENI" ]] || die "VIP $VIP is not on SRC ENI"
st=$(replica_status $DST); [[ $st == "ON ON" ]] || die "DST replica not running: $st"
ro_src=$(rsql $SRC "SELECT @@read_only, @@super_read_only"); ro_dst=$(rsql $DST "SELECT @@read_only, @@super_read_only")
[[ $ro_src == $'0\t0' ]] || die "SRC is not writable: $ro_src"
[[ $ro_dst == $'1\t1' ]] || die "DST is not super_read_only: $ro_dst"
lag=$(rsql $DST "SELECT COUNT(*) FROM performance_schema.replication_applier_status_by_worker WHERE LAST_ERROR_NUMBER<>0")
[[ $lag == 0 ]] || die "DST applier has errors"
hssh $SRC "ip -br addr show $DEV | grep -q ' $VIP/'" || die "VIP not configured on SRC OS"
for id in $SRC $DST; do hssh $id true; done   # ssh 연결을 미리 열어 둔다
log "precheck ok"
[[ $DRY == --dry-run ]] && { log "dry-run: stop before any change"; exit 0; }

reopen_src() { log "ABORT: reopen SRC writes and reattach DST"; rsql $SRC "SET PERSIST super_read_only=OFF; SET PERSIST read_only=OFF;"; point_replica $DST $SRC_IP; log "aborted, SRC writable: $(rsql $SRC 'SELECT @@read_only')"; exit 2; }

os_vip_add() { hssh $1 "ip -br addr show $DEV | grep -q ' $VIP/' || sudo ip addr add $VIP/$VIP_CIDR dev $DEV; printf 'network:\n  version: 2\n  ethernets:\n    $DEV:\n      addresses: [$VIP/$VIP_CIDR]\n' | sudo tee /etc/netplan/60-fanq-vip.yaml >/dev/null && sudo chmod 600 /etc/netplan/60-fanq-vip.yaml && ip -br addr show $DEV | grep -q ' $VIP/'"; }
os_vip_del() { hssh $1 "sudo ip addr del $VIP/$VIP_CIDR dev $DEV 2>/dev/null; sudo rm -f /etc/netplan/60-fanq-vip.yaml; ! ip -br addr show $DEV | grep -q ' $VIP/'"; }

# VIP 이동(#718). AWS 재할당, SRC OS에서 빼기, DST OS에 붙이기를 동시에 한다. 셋 다 쓰기를 열지 않으므로 순서가 필요 없다.
# SRC가 읽기 전용인 동안에만 부른다. DST는 아직 super_read_only라 VIP가 먼저 옮겨져도 쓰기를 받지 않는다.
vip_move() {
  local rc=0 a s d
  aws ec2 assign-private-ip-addresses --network-interface-id $DST_ENI --private-ip-addresses $VIP --allow-reassignment >/dev/null & a=$!
  os_vip_del $SRC & s=$!
  os_vip_add $DST & d=$!
  if wait $a; then log "aws vip reassigned"; else log "aws vip assign failed"; rc=1; fi
  wait $s || log "WARN VIP still on SRC OS"
  wait $d || { log "VIP add on DST OS failed"; rc=1; }
  [[ $rc == 0 && $(vip_owner_eni) == "$DST_ENI" ]] || { log "VIP owner check failed after move"; return 1; }
  log "os vip moved"
}
# VIP를 SRC로 되돌린다. DST 쓰기를 열기 전 실패에서만 부른다
vip_back() {
  aws ec2 assign-private-ip-addresses --network-interface-id $SRC_ENI --private-ip-addresses $VIP --allow-reassignment >/dev/null || return 1
  os_vip_del $DST || log "WARN VIP still on DST OS"
  os_vip_add $SRC || return 1
  [[ $(vip_owner_eni) == "$SRC_ENI" ]]
}
# VIP 이동을 시작한 뒤의 중단: 이동이 끝나기를 기다리고 VIP를 SRC로 되돌린 뒤 SRC를 다시 연다.
# 되돌리기에 실패하면 두 DB 모두 쓰기를 닫은 채 멈춘다(사람이 판단).
abort_after_vip() { log "ABORT after VIP move started: $1"; [[ -n ${VPID:-} ]] && { wait $VPID; VPID=; }
  vip_back || die "VIP move-back failed; both DBs stay read-only"; log "vip back on SRC"; reopen_src; }

# 1. SRC 읽기 전용. 이 순간부터 앱 쓰기는 오류(1290)를 받는다
log "T_ro begin"
rsql $SRC "SET PERSIST read_only=ON; SET PERSIST super_read_only=ON;" || reopen_src
# 2. VIP 이동을 백그라운드로 시작한다. 아래 연결 끊기, GTID 확인, 복제 중지와 겹친다
vip_move & VPID=$!
# 남은 앱 연결을 끊는다(복제와 시스템 연결은 남긴다). 앱 풀은 끊긴 연결을 버리고 VIP로 다시 붙는다
rsql $SRC "SELECT GROUP_CONCAT(CONCAT('KILL ',id) SEPARATOR ';') FROM information_schema.processlist WHERE user NOT IN ('root','system user','event_scheduler','$REPL_USER') AND command<>'Binlog Dump GTID'" | { read -r k; [[ $k == NULL || -z $k ]] || rsql $SRC "$k;" 2>/dev/null; }
G=$(rsql $SRC "SELECT REPLACE(@@gtid_executed, CHAR(10), '')")
# 빈 값이면 아래 대기가 바로 0을 돌려줘 따라오지 않은 DST를 열 수 있다
[[ -n $G && $G != NULL ]] || abort_after_vip "empty SRC gtid_executed"
log "T_ro done gtid=$G"

# 3. DST가 같은 GTID까지 따라왔는지 (최대 GTID_WAIT초)
w=$(rsql $DST "SELECT WAIT_FOR_EXECUTED_GTID_SET('$G', $GTID_WAIT)")
[[ $w == 0 ]] || abort_after_vip "gtid wait failed: $w"
log "gtid caught up"

# 4. DST 복제 중지
rsql $DST "STOP REPLICA; RESET REPLICA ALL;" || abort_after_vip "stop replica failed"
log "replica stopped on DST"

# 5. VIP 이동 완료 확인. 실패하면 VIP를 SRC로 되돌리고 SRC를 다시 연다(DST 쓰기는 아직 닫혀 있다)
wait $VPID || { VPID=; abort_after_vip "vip move failed"; }
VPID=

# 6. DST 쓰기 열기. GTID 같음, 복제 중지, VIP 이동이 모두 성공한 뒤에만 연다
rsql $DST "SET PERSIST super_read_only=OFF; SET PERSIST read_only=OFF;" || die "open DST failed"
log "T_open DST writable"

# 7. SRC를 DST의 복제본으로 (되돌리기 대비)
point_replica $SRC $DST_IP || log "WARN SRC reverse replica failed"
sleep 2; log "reverse replica on SRC: $(replica_status $SRC)"
log "switch done"
