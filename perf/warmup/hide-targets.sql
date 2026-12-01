-- ASG JVM warmup: hide one boot's warmup targets from public lists (~150 s after create-targets.sql).
-- Inputs (session variables): @drop_id, @fm_event_id, @performance_id, @auction_id (the row create-targets.sql returned).
-- A NULL input skips that target. Every statement only touches rows whose title starts with '[점검] 워밍업 '
-- (performances have no title: the row must sit under the same warmup lifetime, see notes.md), so a wrong id
-- cannot hide real content. Safe to run twice: a second run changes nothing.
-- Run with the plain mysql client without --force. The only result set is the final summary row.
-- The app's own workers finish the job (see notes.md): drop queue entries close within ~1 s, the fan meeting
-- close worker closes the event within ~1 s and runs its draw, the auction scheduler closes a bid-on auction.

START TRANSACTION;

-- ------------------------------------------------------------------ DROP
-- CANCELLED is the only status GET /api/drops leaves out (DropQueryService.getList lists SCHEDULED, OPEN, CLOSED),
-- and GET /api/drops/{id} answers 404 for it (DropStatus.isPublished). Same change as Drop.cancel (#430):
-- status + cancelled_at. Queue entries and active holds are left to the app: not on sale -> WAITING entries close,
-- ADMITTED entries expire, reservations expire and release stock.
-- Paid (CONFIRMED) warmup reservations of a CANCELLED drop are refunded by the 00:30 KST DropCancelRefundJob.
UPDATE drops
SET status = 'CANCELLED', cancelled_at = UTC_TIMESTAMP(6)
WHERE id = @drop_id AND title LIKE '[점검] 워밍업 %' AND status <> 'CANCELLED';
SET @drop_rows = ROW_COUNT();

-- ------------------------------------------------------------------ FAN MEETING
-- Not CANCELLED: OPEN -> CANCELLED is not a state-machine transition (FanMeetingEvent.cancel needs SCHEDULED
-- before opening), and INV-FM-18 flags a CANCELLED event that has any application row (withdrawn rows stay).
-- Instead end the entry window now. The close worker (findIdsToClose: OPEN and entry_closes_at <= now) closes it
-- within ~1 s and opens the draw: no APPLIED rows -> RECRUITMENT_COMPLETED at once, otherwise a normal draw.
-- GET /api/fan-meetings without status lists only SCHEDULED and OPEN, so the event leaves the public list.
-- entry_closes_at stays > entry_opens_at (ck_fan_meeting_events_entry_period).
UPDATE fan_meeting_events
SET entry_closes_at = GREATEST(UTC_TIMESTAMP(6), entry_opens_at + INTERVAL 1 MICROSECOND),
    updated_at = UTC_TIMESTAMP(6)
WHERE event_id = @fm_event_id AND title LIKE '[점검] 워밍업 %' AND status = 'OPEN'
  AND entry_closes_at > UTC_TIMESTAMP(6);
SET @fm_rows = ROW_COUNT();

-- ------------------------------------------------------------------ TICKETING PERFORMANCE
-- deleted_at is what OrganizerPerformanceService delete sets (Performance.markDeleted). Every public read filters
-- it (concert performance list, findPublishedBookingPerformance, isPerformancePublished). Unlike the API, seats
-- and reservations are kept: the API refuses to delete a performance with any hold history.
-- Guard: only a performance created at or after the warmup drop of the same boot, under a published concert.
UPDATE performances p
JOIN drops d ON d.id = @drop_id AND d.title LIKE '[점검] 워밍업 %'
SET p.deleted_at = UTC_TIMESTAMP(6)
WHERE p.id = @performance_id AND p.deleted_at IS NULL
  AND p.booking_opens_at = d.opens_at;
SET @performance_rows = ROW_COUNT();

-- ------------------------------------------------------------------ AUCTION
-- There is no CANCELLED auction status (AuctionStatus: SCHEDULED, OPEN, CLOSED; ck_auctions_status), and
-- GET /api/auctions without a status lists every status, CLOSED included (the /auctions page uses that).
-- Lock the row first so a bid in flight finishes before we decide (bids lock the same row).
SELECT auction_id INTO @auction_locked FROM auctions
WHERE auction_id = @auction_id AND title LIKE '[점검] 워밍업 %' FOR UPDATE;
SET @auction_bids = (SELECT COUNT(*) FROM auction_bids WHERE auction_id = @auction_id);

-- a) No bid: delete the row, the same hard delete SellerAuctionService.delete does. Nothing else references a
--    bidless auction (auction_bids, auction_results, auction_images, credit SALE rows are all empty for it).
DELETE FROM auctions
WHERE auction_id = @auction_id AND title LIKE '[점검] 워밍업 %' AND status <> 'CLOSED'
  AND NOT EXISTS (SELECT 1 FROM auction_bids b WHERE b.auction_id = @auction_id)
  AND NOT EXISTS (SELECT 1 FROM auction_images i WHERE i.auction_id = @auction_id)
  AND NOT EXISTS (SELECT 1 FROM auction_results r WHERE r.auction_id = @auction_id);
SET @auction_deleted = ROW_COUNT();

-- b) Bids exist: never write CLOSED by hand (it would need auction_results, a CAPTURED hold, wallet and SALE
--    ledger rows in the same commit: INV-AU-13, INV-AU-18, "CLOSED and result go together", "no HELD hold on a
--    CLOSED auction"). Move the end to now and let AuctionScheduler -> AuctionCloseService.close settle it as SOLD
--    within ~1 s. The end is never before the last accepted bid (INV-AU-11). base_ends_at moves with it to keep
--    ck_auctions_period (starts_at < base_ends_at <= ends_at). revision + 1 lets other servers' revision poll drop
--    their cached detail (ADR-0007). The auction stays visible as CLOSED in the unfiltered list.
UPDATE auctions a
SET a.ends_at = GREATEST(UTC_TIMESTAMP(6),
                         (SELECT MAX(b.accepted_at) + INTERVAL 1 MICROSECOND FROM auction_bids b
                          WHERE b.auction_id = @auction_id)),
    a.base_ends_at = GREATEST(UTC_TIMESTAMP(6),
                              (SELECT MAX(b.accepted_at) + INTERVAL 1 MICROSECOND FROM auction_bids b
                               WHERE b.auction_id = @auction_id)),
    a.revision = a.revision + 1,
    a.updated_at = UTC_TIMESTAMP(6)
WHERE a.auction_id = @auction_id AND a.title LIKE '[점검] 워밍업 %' AND a.status = 'OPEN'
  AND @auction_bids > 0 AND a.ends_at > UTC_TIMESTAMP(6);
SET @auction_closing = ROW_COUNT();

COMMIT;

SELECT @drop_rows AS drop_cancelled, @fm_rows AS fm_entry_closed, @performance_rows AS performance_deleted,
       @auction_deleted AS auction_deleted, @auction_closing AS auction_closing, @auction_bids AS auction_bids;
