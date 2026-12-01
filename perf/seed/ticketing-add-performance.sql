-- 기존 성능 DB에 티켓팅 회차 하나를 더한다. ticketing.sh add가 앞에 SET @seat_count = 1000|5000|10000; 을 붙인다.
-- 좌석 수마다 배치 하나를 쓴다. 1,000석은 공통 시드의 PERF-TICKET 배치를 쓰고, 5,000·10,000석은 처음 한 번만
-- 구역·물리 좌석·배치 좌석을 만든 뒤 다음부터는 같은 배치에 회차만 더한다. 기존 회차·좌석·예약은 바꾸지 않는다.
-- 좌석은 열마다 100석이고 좌표는 (번호, 열)이다. 40_ticketing.sql과 같다.
START TRANSACTION;
SET @venue = (SELECT venue_id FROM concerts WHERE id = 1);
SET @code = IF(@seat_count = 1000, 'PERF-TICKET', CONCAT('PERF-TICKET-', @seat_count));

INSERT INTO venue_sections (venue_id, code, name, floor, status)
SELECT @venue, @code, CONCAT('Perf ', @seat_count), '1', 'ACTIVE' FROM DUAL
WHERE NOT EXISTS (SELECT 1 FROM venue_sections WHERE venue_id = @venue AND code = @code);
SET @section = (SELECT id FROM venue_sections WHERE venue_id = @venue AND code = @code);

INSERT INTO venue_layouts (venue_id, layout_code, version, name, status, published_at)
SELECT @venue, @code, 1, CONCAT('Perf ', @seat_count), 'ACTIVE', UTC_TIMESTAMP(6) FROM DUAL
WHERE NOT EXISTS (SELECT 1 FROM venue_layouts WHERE venue_id = @venue AND layout_code = @code AND version = 1);
SET @layout = (SELECT id FROM venue_layouts WHERE venue_id = @venue AND layout_code = @code AND version = 1);

-- 0 ~ 99,999 번호 생성. 구역에 좌석이 아직 없을 때만 넣는다.
INSERT INTO venue_seats (venue_id, section_id, row_label, seat_number, is_accessible, status)
SELECT @venue, @section, CAST(n DIV 100 AS CHAR), CAST(n MOD 100 AS CHAR), 0, 'ACTIVE'
FROM (SELECT a.d + 10 * b.d + 100 * c.d + 1000 * e.d + 10000 * f.d AS n
      FROM (SELECT 0 d UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4 UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9) a,
           (SELECT 0 d UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4 UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9) b,
           (SELECT 0 d UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4 UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9) c,
           (SELECT 0 d UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4 UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9) e,
           (SELECT 0 d UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4 UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9) f) numbers
WHERE n < @seat_count AND NOT EXISTS (SELECT 1 FROM venue_seats WHERE section_id = @section);

INSERT INTO layout_seats (layout_id, venue_seat_id, venue_id, section_label, row_label, seat_number, pos_x, pos_y, is_sellable)
SELECT @layout, s.id, @venue, 'PERF', s.row_label, s.seat_number, CAST(s.seat_number AS UNSIGNED), CAST(s.row_label AS UNSIGNED), 1
FROM venue_seats s
WHERE s.section_id = @section AND NOT EXISTS (SELECT 1 FROM layout_seats WHERE layout_id = @layout);

-- 배치 좌석 수가 요청과 다르면(예: 같은 코드의 다른 배치) 오류로 끝낸다. 두 행을 돌려주는 서브쿼리가 오류를 낸다.
SELECT IF((SELECT COUNT(*) FROM layout_seats WHERE layout_id = @layout) = @seat_count, 1,
          (SELECT 1 UNION ALL SELECT 2)) AS layout_seat_count_check;

INSERT INTO performances (concert_id, venue_id, layout_id, starts_at, booking_opens_at, booking_closes_at, max_tickets_per_user, status)
VALUES (1, @venue, @layout, UTC_TIMESTAMP(6) + INTERVAL 8 DAY, UTC_TIMESTAMP(6) - INTERVAL 1 DAY, UTC_TIMESTAMP(6) + INTERVAL 7 DAY, 3, 'SCHEDULED');
SET @performance = LAST_INSERT_ID();
INSERT INTO performance_seats (performance_id, layout_id, venue_seat_id, grade, price, status, current_hold_id)
SELECT @performance, @layout, venue_seat_id, 'VIP', 100000, 'AVAILABLE', NULL FROM layout_seats WHERE layout_id = @layout;
COMMIT;
SELECT @performance AS performance_id, COUNT(*) AS seat_count FROM performance_seats WHERE performance_id = @performance;
