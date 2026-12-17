-- slot_db: HOLD 사용 시간 측정 (k6/reservation-saga.js 전체 saga 부하 테스트 결과)
-- HOLD 사용 시간 = 슬롯이 HELD가 된 시각 → 같은 예약의 BookSlot으로 BOOKED가 된 시각
--   그 사이에 SlotHeld 발행 → referral 소비 → BookSlot 발행 → slot 소비가 모두 들어 있다
--   두 시각 모두 slot-service가 p_slot_status_histories.changed_at에 기록하므로 서버 간 시계 차이가 섞이지 않는다
-- HOLD 유지 시간(Slot.HOLD_DURATION)은 300초다. 사용 시간이 이 값을 넘으면 정상 예약이 HOLD_EXPIRED로 실패한다
-- 워밍업(슬롯 0~999번)은 빼고 본 측정(1000번~)만 본다
-- 0번 결과가 0건이 된 뒤(진행 중인 saga가 모두 끝난 뒤)에 1~4번을 본다

-- 0) 아직 HELD로 남은 슬롯. 0이 될 때까지 기다린다 (5분 10초가 지나면 만료 스케줄러가 풀어 0이 된다)
SELECT count(*) AS still_held
FROM p_slots
WHERE equipment_id = 'f0000000-0000-0000-0000-00000000e001'
  AND id::text >= 'f1000000-0000-0000-0000-0000000003e8'
  AND status = 'HELD';

-- 1) 결과 확인. HOLD 수 = BOOK 수이고 HOLD_EXPIRED가 0이면 만료로 실패한 예약이 없다
SELECT reason, count(*)
FROM p_slot_status_histories h
JOIN p_slots s ON s.id = h.slot_id
WHERE s.equipment_id = 'f0000000-0000-0000-0000-00000000e001'
  AND s.id::text >= 'f1000000-0000-0000-0000-0000000003e8'
GROUP BY 1 ORDER BY 2 DESC;

-- 2) HOLD 사용 시간 분포 (초)와 5분 대비 남은 시간
--    headroom_s: 300초 - 최대 사용 시간. 서비스가 이 시간보다 오래 멈추면 HOLD가 만료된다
--                0보다 작으면 이미 만료가 난 것이다
WITH usage AS (
    SELECT h.slot_id, h.reservation_id,
           extract(epoch FROM b.changed_at - h.changed_at) AS used_s
    FROM p_slot_status_histories h
    JOIN p_slots s ON s.id = h.slot_id
    JOIN p_slot_status_histories b
      ON b.slot_id = h.slot_id AND b.reservation_id = h.reservation_id AND b.reason = 'BOOK'
    WHERE s.equipment_id = 'f0000000-0000-0000-0000-00000000e001'
      AND s.id::text >= 'f1000000-0000-0000-0000-0000000003e8'
      AND h.reason = 'HOLD'
)
SELECT count(*)                                                                AS booked,
       round(percentile_cont(0.50) WITHIN GROUP (ORDER BY used_s)::numeric, 3) AS p50_s,
       round(percentile_cont(0.95) WITHIN GROUP (ORDER BY used_s)::numeric, 3) AS p95_s,
       round(percentile_cont(0.99) WITHIN GROUP (ORDER BY used_s)::numeric, 3) AS p99_s,
       round(max(used_s)::numeric, 3)                                          AS max_s,
       round((300 - max(used_s))::numeric, 3)                                  AS headroom_s
FROM usage;

-- 3) 30초 구간별 HOLD 사용 시간 (HOLD 시각 기준)
--    ramp 시나리오에서 부하가 오를수록 사용 시간이 어떻게 늘어나는지 본다
--    holds_per_s가 오르는데 p95_s가 구간마다 계속 커지면 처리량 한계를 넘어 밀리기 시작한 것이다
WITH holds AS (
    SELECT h.slot_id, h.reservation_id, h.changed_at
    FROM p_slot_status_histories h
    JOIN p_slots s ON s.id = h.slot_id
    WHERE s.equipment_id = 'f0000000-0000-0000-0000-00000000e001'
      AND s.id::text >= 'f1000000-0000-0000-0000-0000000003e8'
      AND h.reason = 'HOLD'
), usage AS (
    SELECT floor(extract(epoch FROM h.changed_at - (SELECT min(changed_at) FROM holds)) / 30)::int AS bucket,
           extract(epoch FROM b.changed_at - h.changed_at)                                       AS used_s,
           (b.slot_id IS NULL)                                                                   AS not_booked
    FROM holds h
    LEFT JOIN p_slot_status_histories b
      ON b.slot_id = h.slot_id AND b.reservation_id = h.reservation_id AND b.reason = 'BOOK'
)
SELECT bucket * 30                                                             AS from_s,
       round(count(*) / 30.0, 1)                                               AS holds_per_s,
       count(*) FILTER (WHERE not_booked)                                      AS not_booked,
       round(percentile_cont(0.50) WITHIN GROUP (ORDER BY used_s)::numeric, 3) AS p50_s,
       round(percentile_cont(0.95) WITHIN GROUP (ORDER BY used_s)::numeric, 3) AS p95_s,
       round(max(used_s)::numeric, 3)                                          AS max_s
FROM usage
GROUP BY bucket
ORDER BY bucket;

-- 4) 만료된 HOLD 상세. 1)에서 HOLD_EXPIRED가 있을 때만 본다
--    held_s: HELD가 된 뒤 만료 처리까지 걸린 시간 (300초 + 만료 스캔 간격 10초 안쪽이어야 한다)
SELECT h.slot_id, h.reservation_id, h.changed_at AS held_at, e.changed_at AS expired_at,
       round(extract(epoch FROM e.changed_at - h.changed_at)::numeric, 1) AS held_s
FROM p_slot_status_histories h
JOIN p_slots s ON s.id = h.slot_id
JOIN p_slot_status_histories e
  ON e.slot_id = h.slot_id AND e.reservation_id = h.reservation_id AND e.reason = 'HOLD_EXPIRED'
WHERE s.equipment_id = 'f0000000-0000-0000-0000-00000000e001'
  AND s.id::text >= 'f1000000-0000-0000-0000-0000000003e8'
  AND h.reason = 'HOLD'
ORDER BY h.changed_at
LIMIT 20;

-- 5) 찜이 가장 길게 끊긴 시간 (③ 재배포 시나리오의 멈춤 시간)
--    서비스가 꺼져 있는 동안에는 새 HOLD가 생기지 않는다. 연속된 HOLD 사이 간격 중 가장 긴 것이 멈춘 시간이다
--    멈추기 직전에 HOLD된 예약은 확정 쪽지를 이 시간만큼 기다린다 (최악의 경우)
--    평소 간격은 1/RATE초(초당 2건이면 0.5초) 안팎이다. ①·② 결과에서는 참고만 한다
WITH h AS (
    SELECT h.changed_at,
           h.changed_at - lag(h.changed_at) OVER (ORDER BY h.changed_at) AS gap
    FROM p_slot_status_histories h
    JOIN p_slots s ON s.id = h.slot_id
    WHERE s.equipment_id = 'f0000000-0000-0000-0000-00000000e001'
      AND s.id::text >= 'f1000000-0000-0000-0000-0000000003e8'
      AND h.reason = 'HOLD'
)
SELECT changed_at - gap                          AS stop_from,
       changed_at                                AS resumed_at,
       round(extract(epoch FROM gap)::numeric, 1) AS stopped_s
FROM h
ORDER BY gap DESC NULLS LAST
LIMIT 1;
