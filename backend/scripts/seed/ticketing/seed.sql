-- 로컬 전용. seed.sh가 한 연결에서 실행한다. Flyway 마이그레이션이 아니다.
-- 매번 새 샘플을 추가하며 기존 좌석·예약·주문·결제를 변경하지 않는다.
SET NAMES utf8mb4;
SET time_zone = '+00:00';
SET @sample_key = UUID();
SET @sample_now = UTC_TIMESTAMP(6);

-- seed.py가 동일 화면 미리보기 데이터(layout.json)를 이 연결의 변수로 전달한다.
CREATE TEMPORARY TABLE sample_ticketing_seats AS
SELECT * FROM JSON_TABLE(@sample_layout_json, '$.seats[*]' COLUMNS (
    section_code VARCHAR(10) PATH '$.sectionCode', row_label VARCHAR(10) PATH '$.rowLabel',
    seat_number VARCHAR(10) PATH '$.seatNumber', pos_x DECIMAL(10,2) PATH '$.x',
    pos_y DECIMAL(10,2) PATH '$.y', grade VARCHAR(20) PATH '$.grade',
    price BIGINT PATH '$.price', is_accessible BOOLEAN PATH '$.isAccessible'
)) AS sample;

START TRANSACTION;

-- 공통 로컬 시드의 첫 주최자 계정을 재사용한다.
SET @sample_seller_id = (SELECT id FROM users WHERE id = 901 AND role = 'ORGANIZER');

SET @sample_venue_id = (SELECT id FROM venues WHERE name = '올림픽홀 참고 가상 공연장' AND address = '공식 시설과 무관한 개발용 가상 배치' AND status = 'ACTIVE' ORDER BY id DESC LIMIT 1);
INSERT INTO venues (name, address, timezone, status, created_at)
SELECT '올림픽홀 참고 가상 공연장', '공식 시설과 무관한 개발용 가상 배치', 'Asia/Seoul', 'ACTIVE', @sample_now WHERE @sample_venue_id IS NULL;
SET @sample_venue_id = COALESCE(@sample_venue_id, LAST_INSERT_ID());

INSERT INTO venue_sections (venue_id, code, name, floor, status)
SELECT @sample_venue_id, sample.code, CONCAT(sample.code, '구역'), '1F', 'ACTIVE'
FROM (SELECT 'A' AS code UNION ALL SELECT 'B' UNION ALL SELECT 'C') sample
WHERE NOT EXISTS (SELECT 1 FROM venue_sections section WHERE section.venue_id = @sample_venue_id AND section.code = sample.code);

INSERT INTO venue_seats (venue_id, section_id, row_label, seat_number, is_accessible, status)
SELECT @sample_venue_id, section.id, sample.row_label, sample.seat_number, sample.is_accessible, 'ACTIVE'
FROM sample_ticketing_seats sample
JOIN venue_sections section ON section.venue_id = @sample_venue_id AND section.code = sample.section_code
WHERE NOT EXISTS (SELECT 1 FROM venue_seats old WHERE old.section_id = section.id AND old.row_label = sample.row_label AND old.seat_number = sample.seat_number)
ORDER BY CAST(sample.row_label AS UNSIGNED), sample.section_code, CAST(sample.seat_number AS UNSIGNED);

SET @sample_layout_id = (SELECT l.id FROM venue_layouts l WHERE l.venue_id = @sample_venue_id AND l.layout_code = 'LOCAL-ARC-100' AND (SELECT COUNT(*) FROM layout_seats s WHERE s.layout_id = l.id) = 100 ORDER BY l.version DESC LIMIT 1);
SET @sample_layout_version = COALESCE((SELECT MAX(version) + 1 FROM venue_layouts WHERE venue_id = @sample_venue_id AND layout_code = 'LOCAL-ARC-100'), 1);
INSERT INTO venue_layouts (venue_id, layout_code, version, name, status, published_at)
SELECT @sample_venue_id, 'LOCAL-ARC-100', @sample_layout_version, '올림픽홀 반원형 100석', 'PUBLISHED', @sample_now WHERE @sample_layout_id IS NULL;
SET @sample_layout_id = COALESCE(@sample_layout_id, LAST_INSERT_ID());
UPDATE venue_layouts SET name = '올림픽홀 반원형 100석' WHERE id = @sample_layout_id;

INSERT INTO layout_seats (layout_id, venue_seat_id, venue_id, section_label,
                          row_label, seat_number, pos_x, pos_y, is_sellable)
SELECT @sample_layout_id, seat.id, @sample_venue_id, section.name,
       seat.row_label, seat.seat_number, sample.pos_x, sample.pos_y, TRUE
FROM venue_seats seat
JOIN venue_sections section ON section.id = seat.section_id
JOIN sample_ticketing_seats sample ON sample.section_code = section.code
    AND sample.row_label = seat.row_label AND sample.seat_number = seat.seat_number
WHERE seat.venue_id = @sample_venue_id
  AND NOT EXISTS (SELECT 1 FROM layout_seats old WHERE old.layout_id = @sample_layout_id AND old.venue_seat_id = seat.id);

INSERT INTO concerts (venue_id, seller_id, title, description, image_url, status, created_at)
VALUES (@sample_venue_id, @sample_seller_id, '별빛 아래 라이브', '작은 무대에서 만나는 따뜻한 음악의 밤입니다.',
        '/posters/concert-starlight.svg', 'SCHEDULED', @sample_now);
SET @sample_concert_id = LAST_INSERT_ID();

INSERT INTO performances (concert_id, venue_id, layout_id, starts_at, booking_opens_at,
                           booking_closes_at, max_tickets_per_user, status)
VALUES (@sample_concert_id, @sample_venue_id, @sample_layout_id,
        @sample_now - INTERVAL 1 DAY, @sample_now - INTERVAL 9 DAY,
        @sample_now - INTERVAL 2 DAY, 4, 'SCHEDULED');
SET @sample_performance_id = LAST_INSERT_ID();

INSERT INTO performance_seats (performance_id, layout_id, venue_seat_id, grade, price, status, current_hold_id)
SELECT @sample_performance_id, @sample_layout_id, seat.id, sample.grade, sample.price, 'AVAILABLE', NULL
FROM venue_seats seat
JOIN venue_sections section ON section.id = seat.section_id
JOIN sample_ticketing_seats sample ON sample.section_code = section.code
    AND sample.row_label = seat.row_label AND sample.seat_number = seat.seat_number
WHERE seat.venue_id = @sample_venue_id ORDER BY seat.id;

COMMIT;
DROP TEMPORARY TABLE sample_ticketing_seats;

SELECT @sample_concert_id AS concert_id, @sample_performance_id AS performance_id,
       @sample_venue_id AS venue_id, @sample_layout_id AS layout_id;
SELECT grade, price, COUNT(*) AS seats FROM performance_seats
WHERE performance_id = @sample_performance_id GROUP BY grade, price;
-- 선점 API에는 venue_seat_id가 아닌 seat_id를 사용한다.
SELECT id AS seat_id, venue_seat_id, grade, price, status FROM performance_seats
WHERE performance_id = @sample_performance_id ORDER BY id LIMIT 4;
