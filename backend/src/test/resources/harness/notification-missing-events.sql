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
  AND n.notification_id IS NULL;
