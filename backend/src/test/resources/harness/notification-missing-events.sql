-- 읽기 전용 누락 점검. 호출자가 배포 활성화 시각을 @notification_enabled_at에 UTC로 지정한다.
-- 기능 활성화 전 및 90일 보관 기간 밖 결과는 비교하지 않는다.
SELECT 'AUCTION_WON' AS notification_type, CAST(a.auction_id AS CHAR) AS event_id, b.bidder_user_id AS user_id
FROM auction_results r
JOIN auctions a ON a.auction_id = r.auction_id
JOIN auction_bids b ON b.auction_bid_id = r.winning_bid_id
LEFT JOIN notifications n ON n.user_id = b.bidder_user_id
    AND n.event_key = CONCAT('WON:', a.auction_id)
WHERE r.result_type = 'SOLD'
  AND r.finalized_at >= @notification_enabled_at
  AND r.finalized_at >= UTC_TIMESTAMP(6) - INTERVAL 90 DAY
  AND n.notification_id IS NULL
UNION ALL
SELECT 'AUCTION_SOLD', CAST(a.auction_id AS CHAR), a.seller_user_id
FROM auction_results r
JOIN auctions a ON a.auction_id = r.auction_id
LEFT JOIN notifications n ON n.user_id = a.seller_user_id
    AND n.event_key = CONCAT('SOLD:', a.auction_id)
WHERE r.result_type = 'SOLD'
  AND r.finalized_at >= @notification_enabled_at
  AND r.finalized_at >= UTC_TIMESTAMP(6) - INTERVAL 90 DAY
  AND n.notification_id IS NULL
UNION ALL
SELECT 'AUCTION_UNSOLD', CAST(a.auction_id AS CHAR), a.seller_user_id
FROM auction_results r
JOIN auctions a ON a.auction_id = r.auction_id
LEFT JOIN notifications n ON n.user_id = a.seller_user_id
    AND n.event_key = CONCAT('UNSOLD:', a.auction_id)
WHERE r.result_type = 'UNSOLD'
  AND r.finalized_at >= @notification_enabled_at
  AND r.finalized_at >= UTC_TIMESTAMP(6) - INTERVAL 90 DAY
  AND n.notification_id IS NULL
UNION ALL
SELECT 'CREDIT_REFUNDED', CAST(c.credit_charge_id AS CHAR), c.user_id
FROM credit_charges c
LEFT JOIN notifications n ON n.user_id = c.user_id
    AND n.event_key = CONCAT('REFUNDED:', c.credit_charge_id)
WHERE c.status = 'REFUNDED'
  AND c.updated_at >= @notification_enabled_at
  AND c.updated_at >= UTC_TIMESTAMP(6) - INTERVAL 90 DAY
  AND n.notification_id IS NULL
UNION ALL
SELECT 'CREDIT_REFUND_REJECTED', CAST(c.credit_charge_id AS CHAR), c.user_id
FROM credit_transactions t
JOIN credit_charges c ON c.credit_charge_id = CAST(
    SUBSTRING_INDEX(SUBSTRING_INDEX(t.operation_key, ':', 2), ':', -1) AS UNSIGNED)
LEFT JOIN notifications n ON n.user_id = c.user_id
    AND n.event_key = CONCAT('REFUND_REJECTED:', c.credit_charge_id, ':',
        SUBSTRING_INDEX(t.operation_key, ':', -1))
WHERE t.transaction_type = 'REFUND_REVERT'
  AND t.created_at >= @notification_enabled_at
  AND t.created_at >= UTC_TIMESTAMP(6) - INTERVAL 90 DAY
  AND n.notification_id IS NULL
UNION ALL
SELECT 'FANMEETING_WON', CAST(o.order_id AS CHAR), o.user_id
FROM fan_meeting_orders o
JOIN fan_meeting_selections s ON s.selection_id = o.selection_id
LEFT JOIN notifications n ON n.user_id = o.user_id
    AND n.event_key = CONCAT('FANMEETING_WON:', o.order_id)
WHERE s.selection_type = 'WINNER'
  AND o.issued_at >= @notification_enabled_at
  AND o.issued_at >= UTC_TIMESTAMP(6) - INTERVAL 90 DAY
  AND n.notification_id IS NULL
UNION ALL
SELECT 'FANMEETING_PROMOTED', CAST(o.order_id AS CHAR), o.user_id
FROM fan_meeting_orders o
JOIN fan_meeting_selections s ON s.selection_id = o.selection_id
LEFT JOIN notifications n ON n.user_id = o.user_id
    AND n.event_key = CONCAT('FANMEETING_PROMOTED:', o.order_id)
WHERE s.selection_type = 'RESERVE'
  AND o.issued_at >= @notification_enabled_at
  AND o.issued_at >= UTC_TIMESTAMP(6) - INTERVAL 90 DAY
  AND n.notification_id IS NULL
UNION ALL
SELECT 'FANMEETING_EXPIRED', CAST(o.order_id AS CHAR), o.user_id
FROM fan_meeting_orders o
LEFT JOIN notifications n ON n.user_id = o.user_id
    AND n.event_key = CONCAT('FANMEETING_EXPIRED:', o.order_id)
WHERE o.status = 'EXPIRED'
  AND o.updated_at >= @notification_enabled_at
  AND o.updated_at >= UTC_TIMESTAMP(6) - INTERVAL 90 DAY
  AND n.notification_id IS NULL
UNION ALL
SELECT 'FANMEETING_REFUNDED', CAST(o.order_id AS CHAR), o.user_id
FROM fan_meeting_orders o
LEFT JOIN notifications n ON n.user_id = o.user_id
    AND n.event_key = CONCAT('FANMEETING_REFUNDED:', o.order_id)
WHERE o.status = 'REFUNDED'
  AND o.updated_at >= @notification_enabled_at
  AND o.updated_at >= UTC_TIMESTAMP(6) - INTERVAL 90 DAY
  AND n.notification_id IS NULL
UNION ALL
SELECT 'TICKET_CANCELLED', CAST(r.id AS CHAR), r.user_id
FROM ticket_reservations r
LEFT JOIN notifications n ON n.user_id = r.user_id
    AND n.event_key = CONCAT('TICKET_CANCELLED:', r.id)
WHERE r.organizer_cancelled_at IS NOT NULL
  AND r.status = 'CONFIRMED'
  AND r.organizer_cancelled_at >= @notification_enabled_at
  AND r.organizer_cancelled_at >= UTC_TIMESTAMP(6) - INTERVAL 90 DAY
  AND n.notification_id IS NULL
UNION ALL
SELECT 'TICKET_REFUNDED', CAST(r.id AS CHAR), r.user_id
FROM ticket_reservations r
JOIN orders o ON o.id = r.order_id
LEFT JOIN notifications n ON n.user_id = r.user_id
    AND n.event_key = CONCAT('TICKET_REFUNDED:', r.id)
WHERE r.status = 'CANCELLED'
  AND o.status = 'REFUNDED'
  AND o.updated_at >= @notification_enabled_at
  AND o.updated_at >= UTC_TIMESTAMP(6) - INTERVAL 90 DAY
  AND n.notification_id IS NULL
UNION ALL
SELECT 'DROP_CANCELLED', CAST(r.id AS CHAR), r.user_id
FROM drop_reservations r
JOIN drops d ON d.id = r.drop_id
JOIN orders o ON o.id = r.order_id
LEFT JOIN notifications n ON n.user_id = r.user_id
    AND n.event_key = CONCAT('DROP_CANCELLED:', r.id)
WHERE d.status = 'CANCELLED'
  AND r.status = 'CONFIRMED'
  AND o.status = 'PAID'
  AND r.updated_at <= d.cancelled_at
  AND d.cancelled_at >= @notification_enabled_at
  AND d.cancelled_at >= UTC_TIMESTAMP(6) - INTERVAL 90 DAY
  AND n.notification_id IS NULL
UNION ALL
SELECT 'DROP_REFUNDED', CAST(r.id AS CHAR), r.user_id
FROM drop_reservations r
LEFT JOIN notifications n ON n.user_id = r.user_id
    AND n.event_key = CONCAT('DROP_REFUNDED:', r.id)
WHERE r.status = 'RESTORED'
  AND r.updated_at >= @notification_enabled_at
  AND r.updated_at >= UTC_TIMESTAMP(6) - INTERVAL 90 DAY
  AND n.notification_id IS NULL;
