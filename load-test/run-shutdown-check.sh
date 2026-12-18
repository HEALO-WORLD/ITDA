#!/usr/bin/env bash
# slot-service 종료 시 남은 Outbox 발행(#325)을 EC2에서 한 번에 검증한다 (EC2 ~/itda 에서 실행)
#   예약 부하(초당 2건, 3분) 중 slot-service를 재시작하고, 옛 컨테이너의 종료 로그로 아래를 판정한다
#     [1] 마지막 HoldRequested 수신 뒤에 Outbox 발행이 있다
#     [2] Kafka 리스너가 멈춘 뒤 "종료 전 Outbox 발행 완료 ... remaining=0" 로그가 있다
#     [3] 강제 종료(SIGKILL) 없이 정상 종료했다 (로그 끝에 "Shutdown completed")
#   참고로 새 인스턴스의 첫 발행 3건, 재시작 시간, HOLD 사용 시간(result-hold-usage.sql)도 보여 준다
#
# 사용법
#   bash load-test/run-shutdown-check.sh <이름> [재시작 시점(초)=100]
#   예) bash load-test/run-shutdown-check.sh fix-1
#   비밀번호는 실행 중에 묻는다. 환경변수 PW가 있으면 그 값을 쓴다
#
# 결과
#   load-test/results/shutdown-<이름>-old.log    옛 컨테이너 로그 (재시작 직전부터)
#   load-test/results/shutdown-<이름>-k6.txt     k6 출력
#   load-test/results/shutdown-<이름>.txt        result-hold-usage.sql 결과
#
# 전제: docs/HOLD_DURATION_TEST.md 7.1과 같은 환경 (모든 서비스 healthy, load-test/sql 파일)
set -uo pipefail

NAME=${1:?이름이 필요합니다 (예: fix-1)}
RESTART_AT=${2:-100}

cd "$(dirname "$0")/.." || exit 1
DC=(docker compose -f docker-compose.yml -f docker-compose.app.yml)
PGU=$(grep '^POSTGRES_USER=' .env | cut -d= -f2)
SLOT=itda-slot-service
RESULTS=load-test/results
OLD_LOG=$RESULTS/shutdown-$NAME-old.log
K6_OUT=$RESULTS/shutdown-$NAME-k6.txt
mkdir -p "$RESULTS"

if [ -z "${PW:-}" ]; then
    read -r -s -p "부하 테스트 계정 비밀번호: " PW; echo
fi

psql_db() { docker exec -i itda-postgres psql -U "$PGU" -d "$@"; }
now() { date '+%H:%M:%S'; }

wait_healthy() {
    until [ "$(docker inspect -f '{{.State.Health.Status}}' "$1" 2>/dev/null)" = "healthy" ]; do sleep 1; done
}

# ---------- 0. 준비 확인 ----------
# healthcheck가 있는 컨테이너만 확인한다 (kafka-init처럼 끝나는 컨테이너는 제외)
for ctr in itda-postgres itda-eureka-server itda-institution-service itda-slot-service itda-referral-service itda-gateway-service; do
    status=$(docker inspect -f '{{.State.Health.Status}}' "$ctr" 2>/dev/null || echo "없음")
    [ "$status" = "healthy" ] || { echo "$ctr 상태가 $status 라서 중단합니다"; exit 1; }
done

# ---------- 1. 데이터 초기화 (7.1 reset_all과 같음) ----------
psql_db referral_db -v ON_ERROR_STOP=1 < load-test/sql/reset-referral.sql > /dev/null \
    || { echo "referral 초기화 실패"; exit 1; }
out=$(psql_db slot_db -v ON_ERROR_STOP=1 < load-test/sql/reset-slot.sql) \
    || { echo "slot 초기화 실패"; echo "$out"; exit 1; }
echo "$out" | grep -q 'AVAILABLE | 10000' || { echo "slot 초기화 결과 이상"; echo "$out"; exit 1; }
echo "[$(now)] 초기화 완료 (AVAILABLE 10000)"

# ---------- 2. 부하 시작 (백그라운드) ----------
docker run --rm -i --network host --user "$(id -u):$(id -g)" -v "$PWD/load-test:/load-test" grafana/k6 run \
    -e TARGET=ec2 -e GATEWAY=http://localhost:8080 -e LOGIN_PASSWORD="$PW" -e RATE=2 -e DURATION=3m \
    /load-test/k6/reservation-saga.js > "$K6_OUT" 2>&1 < /dev/null &
k6_pid=$!
echo "[$(now)] k6 시작 (3분). ${RESTART_AT}초 뒤 slot-service를 재시작합니다"
sleep "$RESTART_AT"

# ---------- 3. 옛 컨테이너 로그를 받으면서 재시작 ----------
# --force-recreate가 옛 컨테이너를 지우므로 로그를 먼저 받아 둔다. 컨테이너가 지워지면 받기가 저절로 끝난다
docker logs -f --since 1s "$SLOT" > "$OLD_LOG" 2>&1 &
logs_pid=$!
sleep 1
t0=$(date +%s)
echo "[$(now)] slot-service 재시작"
"${DC[@]}" up -d --force-recreate slot-service > /dev/null 2>&1
wait "$logs_pid" 2>/dev/null
t_old_gone=$(date +%s)
wait_healthy "$SLOT"
t_healthy=$(date +%s)
echo "[$(now)] healthy. 옛 컨테이너 종료까지 $((t_old_gone - t0))초, healthy까지 $((t_healthy - t0))초"

# ---------- 4. 부하 종료·HELD 정리 대기·결과 ----------
echo "[$(now)] k6 종료를 기다립니다 (재시작 중 의뢰 생성 실패로 threshold 에러가 나는 것은 정상)"
wait "$k6_pid" 2>/dev/null
while :; do
    n=$(psql_db slot_db -tA -c \
        "SELECT count(*) FROM p_slots WHERE equipment_id='f0000000-0000-0000-0000-00000000e001' AND status='HELD'")
    [ "$n" = "0" ] && break
    echo "[$(now)] still_held=$n"; sleep 5
done
psql_db slot_db < load-test/sql/result-hold-usage.sql > "$RESULTS/shutdown-$NAME.txt"

# ---------- 5. 판정 ----------
line_of_last() { grep -n "$1" "$OLD_LOG" | tail -1 | cut -d: -f1; }
pass=0; fail=0
verdict() {   # verdict <통과 여부 0/1> <설명>
    if [ "$1" = 0 ]; then echo "  PASS  $2"; pass=$((pass + 1)); else echo "  FAIL  $2"; fail=$((fail + 1)); fi
}

echo
echo "===== 판정: $NAME ====="
hold_line=$(line_of_last 'slot-commands 수신. type=HoldRequested')
stopped_line=$(line_of_last 'Consumer stopped')
flush_line=$(line_of_last '종료 전 Outbox 발행')

if [ -n "$hold_line" ]; then
    after=$(tail -n +"$((hold_line + 1))" "$OLD_LOG" | grep -c 'Outbox 발행 완료. id=')
    [ "$after" -gt 0 ]; verdict $? "[1] 마지막 HoldRequested 수신(${hold_line}행) 뒤 Outbox 발행 ${after}건"
else
    verdict 1 "[1] 옛 로그에 HoldRequested 수신이 없습니다 (재시작 시점에 부하가 없었는지 확인)"
fi

if [ -n "$flush_line" ] && [ -n "$stopped_line" ] && [ "$flush_line" -gt "$stopped_line" ] \
    && sed -n "${flush_line}p" "$OLD_LOG" | grep -q 'remaining=0'; then
    verdict 0 "[2] 리스너 정지(${stopped_line}행) 뒤 종료 발행, 남은 이벤트 0건"
else
    verdict 1 "[2] 리스너 정지 뒤 'remaining=0' 종료 발행 로그가 없습니다"
fi

tail -20 "$OLD_LOG" | grep -q 'Shutdown completed'
verdict $? "[3] 정상 종료 (로그 끝에 Shutdown completed)"

echo
echo "----- 옛 인스턴스 종료 로그 (핵심 줄) -----"
grep -nE 'slot-commands 수신|Outbox 발행 완료|종료 전 Outbox|Consumer stopped|Commencing graceful|Shutdown completed' "$OLD_LOG" \
    | tail -15 | cut -c1-220
echo
echo "----- 새 인스턴스의 첫 발행 3건 (참고) -----"
docker logs "$SLOT" 2>&1 | grep 'Outbox 발행 완료. id=' | head -3 | cut -c1-220
echo
echo "----- HOLD 사용 시간 (result-hold-usage.sql) -----"
cat "$RESULTS/shutdown-$NAME.txt"
echo
echo "결과: PASS $pass / FAIL $fail   (옛 로그: $OLD_LOG)"
[ "$fail" = 0 ]
