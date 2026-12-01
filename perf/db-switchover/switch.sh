#!/usr/bin/env bash
# DB 복제본 전환 (#696). 쓰기를 받는 DB(SRC)에서 따라오는 복제본(DST)으로 DB VIP와 쓰기를 넘긴다.
#   LOG=<경로> bash switch.sh <SRC 인스턴스 ID> <DST 인스턴스 ID> [--dry-run]
# 순서: 사전 확인 -> SRC super_read_only와 앱 연결 끊기 -> DST가 SRC GTID까지 따라옴 확인 -> DST 복제 중지
#       -> VIP 이동(AWS 재할당, SRC OS에서 빼고 DST OS에 붙임) -> DST 쓰기 열기 -> SRC를 DST의 복제본으로 돌림.
# 불변식: 두 DB가 동시에 쓰기를 받지 않는다(DST 쓰기는 SRC가 읽기 전용이 되고 GTID가 같아진 뒤에만 연다).
#         커밋된 쓰기를 잃지 않는다(GTID 같음 확인 실패면 VIP를 옮기지 않고 SRC 쓰기를 다시 연다).
# 중단 절차: VIP 이동 전에 실패하면 SRC 쓰기를 다시 열고 DST 복제를 다시 붙인다. VIP 이동 뒤 실패하면 쓰기를 열지 않고 멈춘다(사람이 판단).
set -uo pipefail
cd "$(dirname "$0")"; source ./dbsw-lib.sh
SRC=${1:?SRC id}; DST=${2:?DST id}; DRY=${3:-}
GTID_WAIT=${GTID_WAIT:-10}
SRC_ENI=$(eni_of $SRC); DST_ENI=$(eni_of $DST); SRC_IP=$(priv_of $SRC); DST_IP=$(priv_of $DST)
prime_pub $SRC; prime_pub $DST
log "switch start SRC=$SRC($SRC_IP,$SRC_ENI) DST=$DST($DST_IP,$DST_ENI) VIP=$VIP"

# 0. 사전 확인 (읽기만)
[[ $(vip_owner_eni) == $SRC_ENI ]] || die "VIP $VIP is not on SRC ENI"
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

# 1. SRC 읽기 전용. 이 순간부터 앱 쓰기는 오류(1290)를 받는다
log "T_ro begin"
rsql $SRC "SET PERSIST read_only=ON; SET PERSIST super_read_only=ON;" || reopen_src
# 남은 앱 연결을 끊는다(복제와 시스템 연결은 남긴다). 앱 풀은 끊긴 연결을 버리고 VIP로 다시 붙는다
rsql $SRC "SELECT GROUP_CONCAT(CONCAT('KILL ',id) SEPARATOR ';') FROM information_schema.processlist WHERE user NOT IN ('root','system user','event_scheduler','$REPL_USER') AND command<>'Binlog Dump GTID'" | { read -r k; [[ $k == NULL || -z $k ]] || rsql $SRC "$k;" 2>/dev/null; }
G=$(rsql $SRC "SELECT REPLACE(@@gtid_executed, CHAR(10), '')")
log "T_ro done gtid=$G"

# 2. DST가 같은 GTID까지 따라왔는지 (최대 GTID_WAIT초)
w=$(rsql $DST "SELECT WAIT_FOR_EXECUTED_GTID_SET('$G', $GTID_WAIT)")
[[ $w == 0 ]] || { log "gtid wait failed: $w"; reopen_src; }
log "gtid caught up"

# 3. DST 복제 중지
rsql $DST "STOP REPLICA; RESET REPLICA ALL;" || { log "stop replica failed"; reopen_src; }
log "replica stopped on DST"

# 4. VIP 이동. AWS 재할당이 실패하면 아직 SRC가 VIP를 가지고 있으므로 SRC를 다시 연다
aws ec2 assign-private-ip-addresses --network-interface-id $DST_ENI --private-ip-addresses $VIP --allow-reassignment >/dev/null || { log "assign failed"; reopen_src; }
log "aws vip reassigned"
hssh $SRC "sudo ip addr del $VIP/$VIP_CIDR dev $DEV; sudo rm -f /etc/netplan/60-fanq-vip.yaml" &
hssh $DST "sudo ip addr add $VIP/$VIP_CIDR dev $DEV && printf 'network:\n  version: 2\n  ethernets:\n    $DEV:\n      addresses: [$VIP/$VIP_CIDR]\n' | sudo tee /etc/netplan/60-fanq-vip.yaml >/dev/null && sudo chmod 600 /etc/netplan/60-fanq-vip.yaml" || die "VIP add on DST OS failed; writes stay closed"
wait
[[ $(vip_owner_eni) == $DST_ENI ]] || die "VIP owner check failed after move; writes stay closed"
log "os vip moved"

# 5. DST 쓰기 열기
rsql $DST "SET PERSIST super_read_only=OFF; SET PERSIST read_only=OFF;" || die "open DST failed"
log "T_open DST writable"

# 6. SRC를 DST의 복제본으로 (되돌리기 대비)
point_replica $SRC $DST_IP || log "WARN SRC reverse replica failed"
sleep 2; log "reverse replica on SRC: $(replica_status $SRC)"
log "switch done"
