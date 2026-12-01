-- ASG JVM warmup: per-boot warmup-only targets (drop, fan meeting, ticketing performance, auction).
-- Written against the migrations up to V20261201_0900 and the entity/service code of 2026-12-01 (#675).
-- Re-check this file whenever a migration touches drops, drop inventory, fan meetings, performances or auctions.
--
-- Inputs (session variables, set by the caller in the same mysql session before sourcing this file):
--   @tag            required. Instance id, e.g. 'i-0abc123'. Every title starts with '[점검] 워밍업 ' + @tag.
--   @organizer_id   optional. ACTIVE ORGANIZER/ADMIN user. Default: lowest-id ACTIVE ORGANIZER that owns a
--                   published, undeleted concert; else lowest-id ACTIVE ORGANIZER.
--   @stock          optional. Drop stock per SKU, default 3000.
-- Optional overrides (leave unset normally):
--   @variant_count  drop SKUs, 1..3, default 1.
--   @bucket_count   drop bucket limit K, default 4 = restless.drop.inventory.bucket-count (application.yml:69).
--                   Must match the app's setting so SQL SKUs look exactly like API-created ones.
--   @seat_target    preferred ticketing seat count, default 2000 (smallest sellable layout >= target, else largest).
--   @fm_close_minutes  fan meeting entry closes this many minutes after now, default 30 (opens now - 1 hour).
--
-- Run with the plain mysql client in batch mode WITHOUT --force: a failed guard raises an error
-- ("ERROR 1242 ... Subquery returns more than 1 row" at the guard's line) and the client stops, so the open
-- transaction is rolled back when the connection closes. The only result set is the final single row:
--   drop_id, variant_ids, fm_event_id, performance_id, auction_id, organizer_id
-- All times are UTC (the app maps DATETIME(6) as TIMESTAMP_UTC).

SET @tag = NULLIF(TRIM(@tag), '');
SET @stock = COALESCE(@stock, 3000);
SET @variant_count = COALESCE(@variant_count, 1);
SET @bucket_count = COALESCE(@bucket_count, 4);
SET @seat_target = COALESCE(@seat_target, 2000);
SET @fm_close_minutes = COALESCE(@fm_close_minutes, 30);
SET @prefix = CONCAT('[점검] 워밍업 ', @tag);

SET @organizer_id = COALESCE(@organizer_id,
    (SELECT u.id FROM users u
     WHERE u.role = 'ORGANIZER' AND u.status = 'ACTIVE'
       AND EXISTS (SELECT 1 FROM concerts c
                   WHERE c.seller_id = u.id AND c.is_published = TRUE AND c.deleted_at IS NULL)
     ORDER BY u.id LIMIT 1),
    (SELECT u.id FROM users u WHERE u.role = 'ORGANIZER' AND u.status = 'ACTIVE' ORDER BY u.id LIMIT 1));

-- Guards. Each one fails with ERROR 1242 on its own line.
-- guard: @tag set and short enough for every title column (VARCHAR(200))
SELECT IF(@tag IS NOT NULL AND CHAR_LENGTH(@tag) <= 64, 1, (SELECT 1 UNION ALL SELECT 2)) INTO @ok;
-- guard: stock 1.., variants 1..3, K 1..16, seat target 1.., entry window 1..
SELECT IF(@stock >= 1 AND @variant_count BETWEEN 1 AND 3 AND @bucket_count BETWEEN 1 AND 16
          AND @seat_target >= 1 AND @fm_close_minutes BETWEEN 10 AND 120, 1, (SELECT 1 UNION ALL SELECT 2)) INTO @ok;
-- guard: organizer is an ACTIVE ORGANIZER or ADMIN (the role the create APIs require)
SELECT IF(EXISTS (SELECT 1 FROM users WHERE id = @organizer_id AND status = 'ACTIVE'
                  AND role IN ('ORGANIZER', 'ADMIN')), 1, (SELECT 1 UNION ALL SELECT 2)) INTO @ok;
-- guard: no live targets with the same tag (a retry after a half-finished boot must hide the old set first)
SELECT IF(NOT EXISTS (SELECT 1 FROM drops WHERE title LIKE CONCAT(@prefix, ' %') AND status <> 'CANCELLED'), 1,
          (SELECT 1 UNION ALL SELECT 2)) INTO @ok;

START TRANSACTION;
SET @now = UTC_TIMESTAMP(6);

-- ------------------------------------------------------------------ 1. DROP
-- Concert: published and undeleted (DropAdminService.register -> ConcertQueryService.getDetail -> getPublicConcert).
-- Prefer the organizer's own concert. drops.organizer_id = concerts.seller_id, as createAsOrganizer stores it.
SET @drop_concert_id = COALESCE(
    (SELECT id FROM concerts WHERE seller_id = @organizer_id AND is_published = TRUE AND deleted_at IS NULL
     ORDER BY id LIMIT 1),
    (SELECT id FROM concerts WHERE is_published = TRUE AND deleted_at IS NULL ORDER BY id LIMIT 1));
-- guard: a published concert exists
SELECT IF(@drop_concert_id IS NOT NULL, 1, (SELECT 1 UNION ALL SELECT 2)) INTO @ok;

-- SCHEDULED is what publish() leaves (Drop.publish). Nothing in the code moves a drop to OPEN; on-sale is
-- decided by status in (SCHEDULED, OPEN) and opens_at <= now < closes_at (Drop.saleStatus/isOnSale).
INSERT INTO drops (concert_id, organizer_id, title, description, image_url, opens_at, closes_at, status,
                   created_at, cancelled_at)
SELECT c.id, c.seller_id, CONCAT(@prefix, ' 드롭'),
       '서버 시작 워밍업 전용 드롭입니다. 구매 대상이 아닙니다.',
       'https://cdn.fanq.com/drops/warmup.png',
       @now - INTERVAL 1 HOUR, @now + INTERVAL 1 DAY, 'SCHEDULED', @now, NULL
FROM concerts c WHERE c.id = @drop_concert_id;
SET @drop_id = LAST_INSERT_ID();

-- SKUs. One INSERT ... SELECT so the ids are consecutive within this statement.
INSERT INTO drop_variants (drop_id, sku_code, option_name, price_amount, is_active)
SELECT @drop_id, CONCAT('WARM-', s.n), ELT(s.n, '블랙', '화이트', '실버 한정'), 59000, TRUE
FROM (SELECT 1 AS n UNION ALL SELECT 2 UNION ALL SELECT 3) s
WHERE s.n <= @variant_count
ORDER BY s.n;

-- SKU head row (DropInventory.initial): total = available = stock, bucket_count = min(K, stock).
-- The frozen quantity columns are NOT NULL with no default, so they are filled like the entity does.
INSERT INTO drop_inventories (variant_id, total_quantity, available_quantity, reserved_quantity, sold_quantity,
                              bucket_count)
SELECT v.id, @stock, @stock, 0, 0, LEAST(@bucket_count, @stock)
FROM drop_variants v WHERE v.drop_id = @drop_id;

-- Buckets (DropInventory.bucketQuantity + DropInventoryRepository.insertBucket):
-- bucket b gets floor(N / K) + (b < N mod K), all available, version 0.
INSERT INTO drop_inventory_buckets (variant_id, bucket_no, total_quantity, available_quantity, reserved_quantity,
                                    sold_quantity)
SELECT i.variant_id, b.n,
       FLOOR(i.total_quantity / i.bucket_count) + (b.n < MOD(i.total_quantity, i.bucket_count)),
       FLOOR(i.total_quantity / i.bucket_count) + (b.n < MOD(i.total_quantity, i.bucket_count)),
       0, 0
FROM drop_inventories i
JOIN drop_variants v ON v.id = i.variant_id AND v.drop_id = @drop_id
JOIN (SELECT 0 AS n UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4 UNION ALL SELECT 5
      UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9 UNION ALL SELECT 10
      UNION ALL SELECT 11 UNION ALL SELECT 12 UNION ALL SELECT 13 UNION ALL SELECT 14 UNION ALL SELECT 15) b
  ON b.n < i.bucket_count;

-- Admission gate per SKU (DropQueueGateRepository.create). rate_window_* default to 0.
INSERT INTO drop_queue_gates (variant_id)
SELECT id FROM drop_variants WHERE drop_id = @drop_id;

SET @variant_ids = (SELECT GROUP_CONCAT(id ORDER BY id) FROM drop_variants WHERE drop_id = @drop_id);

-- ------------------------------------------------------------------ 2. FAN MEETING
-- Inserted directly as OPEN: the open worker only sets status and updated_at (FanMeetingEntryTransitions.open).
-- Opens 1 hour ago so the capacity Lambda never counts it: its scale window is [opens - 710 s, opens + 600 + 420 s]
-- (#675). The API would force a 10-minute window (FanMeetingEvent.validate); the close worker only reads
-- entry_closes_at (FanMeetingEventRepository.findIdsToClose), so closes = now + 30 min still closes itself
-- even if hide-targets.sql never runs. winner 1, reserve 0 keep the draw after the hide small.
SET @fm_opens = @now - INTERVAL 1 HOUR;
SET @fm_closes = @now + INTERVAL @fm_close_minutes MINUTE;
SET @fm_meeting = @fm_closes + INTERVAL 72 HOUR;                  -- >= closes + 48h
INSERT INTO fan_meeting_events (organizer_id, title, status, entry_opens_at, entry_closes_at, opens_at_public,
                                first_notice_scheduled_at, winner_limit, reserve_limit, fee_amount, meeting_at,
                                promotion_closes_at, closed_at, created_at, updated_at)
VALUES (@organizer_id, CONCAT(@prefix, ' 팬미팅'), 'OPEN', @fm_opens, @fm_closes, TRUE,
        @fm_opens,                                               -- notice <= entry opens
        1, 0, 30000, @fm_meeting,
        @fm_meeting - INTERVAL 24 HOUR,                          -- default: meeting - 24h
        NULL, @now, @now);
SET @fm_event_id = LAST_INSERT_ID();

-- ------------------------------------------------------------------ 3. TICKETING PERFORMANCE
-- Pick (concert, layout) at the same venue (FKs performances->concerts(id, venue_id) and ->venue_layouts(id, venue_id)).
-- Concert: published and undeleted (ConcertQueryService.findPublishedBookingPerformance).
-- Candidates, in order:
--   a) a perf-seed layout 'PERF-TICKET%' at the concert's venue (perf-owned data, keeps real demo concerts clean)
--   b) the concert's own layout (concerts.layout_id) whose every sellable section has a concert_section_prices row,
--      i.e. exactly what OrganizerPerformanceService.create + TicketSeatInitializer accept
-- Within a kind: smallest sellable count >= @seat_target, else the largest; then the organizer's concert; then id.
SET @ticket_concert_id = NULL, @ticket_layout_id = NULL, @ticket_venue_id = NULL;
WITH sizes AS (
    SELECT ls.layout_id, COUNT(*) AS seats FROM layout_seats ls
    JOIN venue_layouts l ON l.id = ls.layout_id AND l.status = 'ACTIVE'
    WHERE ls.is_sellable = TRUE
      AND (l.layout_code LIKE 'PERF-TICKET%' OR EXISTS (SELECT 1 FROM concerts c WHERE c.layout_id = l.id))
    GROUP BY ls.layout_id
), candidates AS (
    SELECT c.id AS concert_id, l.id AS layout_id, l.venue_id, s.seats, 0 AS kind, c.seller_id
    FROM concerts c
    JOIN venue_layouts l ON l.venue_id = c.venue_id AND l.layout_code LIKE 'PERF-TICKET%'
    JOIN sizes s ON s.layout_id = l.id
    WHERE c.is_published = TRUE AND c.deleted_at IS NULL
    UNION ALL
    SELECT c.id, l.id, l.venue_id, s.seats, 1, c.seller_id
    FROM concerts c
    JOIN venue_layouts l ON l.id = c.layout_id AND l.venue_id = c.venue_id
    JOIN sizes s ON s.layout_id = l.id
    WHERE c.is_published = TRUE AND c.deleted_at IS NULL
      AND NOT EXISTS (SELECT 1 FROM layout_seats ls
                      LEFT JOIN concert_section_prices p ON p.concert_id = c.id AND p.section_label = ls.section_label
                      WHERE ls.layout_id = l.id AND ls.is_sellable = TRUE AND p.id IS NULL)
)
SELECT x.concert_id, x.layout_id, x.venue_id FROM candidates x
ORDER BY x.kind, (x.seats >= @seat_target) DESC,
         CASE WHEN x.seats >= @seat_target THEN x.seats ELSE -x.seats END,
         (x.seller_id = @organizer_id) DESC, x.concert_id, x.layout_id
LIMIT 1
INTO @ticket_concert_id, @ticket_layout_id, @ticket_venue_id;
-- guard: a usable concert + layout exists
SELECT IF(@ticket_layout_id IS NOT NULL, 1, (SELECT 1 UNION ALL SELECT 2)) INTO @ok;

-- Booking window comes from the performance row only (TicketReservationService.validateBookingTime,
-- TicketQueueService.enter). max_tickets_per_user 4, status 'SCHEDULED' as OrganizerPerformanceService.create.
INSERT INTO performances (concert_id, venue_id, layout_id, starts_at, booking_opens_at, booking_closes_at,
                          max_tickets_per_user, status, deleted_at)
VALUES (@ticket_concert_id, @ticket_venue_id, @ticket_layout_id, @now + INTERVAL 2 DAY,
        @now - INTERVAL 1 HOUR, @now + INTERVAL 1 DAY, 4, 'SCHEDULED', NULL);
SET @performance_id = LAST_INSERT_ID();

-- One AVAILABLE seat per sellable layout seat, in venue_seat_id order (TicketSeatInitializer.initialize).
-- Grade and price per section from concert_section_prices; the PERF-TICKET fallback is the seed's VIP 100000.
INSERT INTO performance_seats (performance_id, layout_id, venue_seat_id, grade, price, status, current_hold_id)
SELECT @performance_id, ls.layout_id, ls.venue_seat_id, COALESCE(p.grade, 'VIP'), COALESCE(p.price, 100000),
       'AVAILABLE', NULL
FROM layout_seats ls
LEFT JOIN concert_section_prices p ON p.concert_id = @ticket_concert_id AND p.section_label = ls.section_label
WHERE ls.layout_id = @ticket_layout_id AND ls.is_sellable = TRUE
ORDER BY ls.venue_seat_id;

-- ------------------------------------------------------------------ 4. AUCTION
-- As Auction.schedule + openIfDue would leave it: access ALL, no performance link, revision 1 (0 at schedule,
-- +1 when the scheduler opens it). base_ends_at = ends_at (ck_auctions_period: starts < base_ends <= ends).
INSERT INTO auctions (seller_user_id, performance_id, title, item_name, item_description, starting_price_amount,
                      minimum_increment_amount, access_policy, required_performance_id, status, starts_at,
                      base_ends_at, ends_at, extension_duration_seconds, closed_at, revision, created_at, updated_at)
VALUES (@organizer_id, NULL, CONCAT(@prefix, ' 경매'), '워밍업 전용 물품', '서버 시작 워밍업 전용 경매입니다.',
        10000, 100, 'ALL', NULL, 'OPEN', @now - INTERVAL 1 HOUR,
        '2099-01-01 00:00:00', '2099-01-01 00:00:00', 60, NULL, 1, @now, @now);
SET @auction_id = LAST_INSERT_ID();

-- guard: every drop SKU has head row, gate and K buckets summing to stock
SELECT IF((SELECT COUNT(*) FROM drop_variants v
           JOIN drop_inventories i ON i.variant_id = v.id
           JOIN drop_queue_gates g ON g.variant_id = v.id
           WHERE v.drop_id = @drop_id
             AND (SELECT COUNT(*) FROM drop_inventory_buckets b WHERE b.variant_id = v.id) = i.bucket_count
             AND (SELECT SUM(b.available_quantity) FROM drop_inventory_buckets b WHERE b.variant_id = v.id) = @stock)
          = @variant_count, 1, (SELECT 1 UNION ALL SELECT 2)) INTO @ok;
-- guard: performance got seats
SELECT IF(EXISTS (SELECT 1 FROM performance_seats WHERE performance_id = @performance_id), 1,
          (SELECT 1 UNION ALL SELECT 2)) INTO @ok;

COMMIT;

SELECT @drop_id AS drop_id, @variant_ids AS variant_ids, @fm_event_id AS fm_event_id,
       @performance_id AS performance_id, @auction_id AS auction_id, @organizer_id AS organizer_id;
