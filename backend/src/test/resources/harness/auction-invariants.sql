-- Auction·Credit 불변식. 쿼리마다 불변식을 어긴 행의 ID를 돌려준다. 0행이면 지켜진 것이다.
-- 경매 테스트가 끝날 때(AuctionFixtures.assertInvariants)와 부하 테스트 뒤 점검에 쓴다.
-- 블록은 "-- name: <이름>"으로 시작한다. 근거: docs/domains/auction/invariants.md, state-machines.md 6절

-- name: INV-AU-07 진행 중 경매의 최고 입찰은 확보돼 있다
SELECT a.auction_id FROM auctions a
JOIN auction_bids b ON b.auction_id = a.auction_id
 AND b.bid_sequence = (SELECT MAX(bid_sequence) FROM auction_bids WHERE auction_id = a.auction_id)
LEFT JOIN credit_holds h ON h.auction_bid_id = b.auction_bid_id AND h.status = 'HELD'
WHERE a.status <> 'CLOSED' AND h.credit_hold_id IS NULL;

-- name: INV-AU-08 추월된 입찰의 확보는 해제돼 있다
SELECT h.credit_hold_id FROM credit_holds h
JOIN auction_bids b ON b.auction_bid_id = h.auction_bid_id
WHERE h.status = 'HELD'
  AND b.bid_sequence < (SELECT MAX(bid_sequence) FROM auction_bids WHERE auction_id = b.auction_id);

-- name: INV-AU-14 지갑의 묶인 금액은 HELD 확보 합계와 같다
SELECT w.credit_wallet_id FROM credit_wallets w
LEFT JOIN credit_holds h ON h.credit_wallet_id = w.credit_wallet_id AND h.status = 'HELD'
GROUP BY w.credit_wallet_id, w.reserved_amount
HAVING w.reserved_amount <> COALESCE(SUM(h.held_amount), 0);

-- name: INV-AU-15 지갑의 보유액·묶인 금액은 내역 합계와 같다
SELECT w.credit_wallet_id FROM credit_wallets w
LEFT JOIN credit_transactions t ON t.credit_wallet_id = w.credit_wallet_id
GROUP BY w.credit_wallet_id, w.balance_amount, w.reserved_amount
HAVING w.balance_amount <> COALESCE(SUM(t.balance_delta), 0)
    OR w.reserved_amount <> COALESCE(SUM(t.reserved_delta), 0);

-- name: INV-AU-03 다음 입찰은 이전 입찰 + 최소 인상액 이상
SELECT b2.auction_bid_id FROM auction_bids b1
JOIN auction_bids b2 ON b2.auction_id = b1.auction_id AND b2.bid_sequence = b1.bid_sequence + 1
JOIN auctions a ON a.auction_id = b1.auction_id
WHERE b2.bid_amount < b1.bid_amount + a.minimum_increment_amount;

-- name: CLOSED와 결과 행은 함께 있다
SELECT a.auction_id FROM auctions a LEFT JOIN auction_results r ON r.auction_id = a.auction_id
WHERE (a.status = 'CLOSED') <> (r.auction_id IS NOT NULL);

-- name: 종료된 경매에 HELD 확보가 없다
SELECT h.credit_hold_id FROM credit_holds h
JOIN auction_bids b ON b.auction_bid_id = h.auction_bid_id
JOIN auctions a ON a.auction_id = b.auction_id
WHERE a.status = 'CLOSED' AND h.status = 'HELD';

-- name: INV-AU-13 SOLD는 마지막 입찰이고 그 확보는 CAPTURED
SELECT r.auction_id FROM auction_results r
LEFT JOIN auction_bids b ON b.auction_bid_id = r.winning_bid_id
LEFT JOIN credit_holds h ON h.auction_bid_id = r.winning_bid_id
WHERE r.result_type = 'SOLD'
  AND (b.bid_sequence <> (SELECT MAX(bid_sequence) FROM auction_bids WHERE auction_id = r.auction_id)
       OR h.status <> 'CAPTURED');

-- name: UNSOLD 경매에는 입찰이 없다
SELECT r.auction_id FROM auction_results r
WHERE r.result_type = 'UNSOLD' AND EXISTS (SELECT 1 FROM auction_bids b WHERE b.auction_id = r.auction_id);

-- name: INV-AU-11 종료 시각 이후 수락된 입찰이 없다
SELECT b.auction_bid_id FROM auction_bids b JOIN auctions a ON a.auction_id = b.auction_id
WHERE a.status = 'CLOSED' AND b.accepted_at >= a.ends_at;

-- name: INV-AU-16 결제된 충전 주문은 CHARGE 내역이 정확히 1건이고 금액과 지갑 주인이 같다. READY에는 CHARGE 내역이 없다
SELECT c.credit_charge_id FROM credit_charges c
LEFT JOIN credit_transactions t
       ON t.transaction_type = 'CHARGE' AND t.operation_key = CONCAT('CHARGE:', c.credit_charge_id)
LEFT JOIN credit_wallets w ON w.credit_wallet_id = t.credit_wallet_id
GROUP BY c.credit_charge_id, c.status, c.amount, c.user_id
HAVING (c.status IN ('PAID', 'REFUND_PENDING', 'REFUNDED') AND (COUNT(t.operation_key) <> 1 OR MAX(t.balance_delta) <> c.amount
                               OR MAX(t.reserved_delta) <> 0 OR MAX(w.user_id) <> c.user_id))
    OR (c.status = 'READY' AND COUNT(t.operation_key) <> 0);

-- name: INV-AU-16 CHARGE 내역마다 PAID 충전 주문이 있다
SELECT t.operation_key FROM credit_transactions t
LEFT JOIN credit_charges c ON t.operation_key = CONCAT('CHARGE:', c.credit_charge_id)
                          AND c.status IN ('PAID', 'REFUND_PENDING', 'REFUNDED')
WHERE t.transaction_type = 'CHARGE' AND c.credit_charge_id IS NULL;

-- name: INV-AU-19 충전 환불 시도별 차감·복구 원장과 충전 주문 상태가 일치한다
SELECT c.credit_charge_id
FROM credit_charges c
LEFT JOIN credit_transactions t
       ON t.operation_key LIKE CONCAT('REFUND:', c.credit_charge_id, ':%')
       OR t.operation_key LIKE CONCAT('REFUND_REVERT:', c.credit_charge_id, ':%')
GROUP BY c.credit_charge_id, c.status, c.amount, c.refund_attempt
HAVING SUM(CASE WHEN t.transaction_type = 'REFUND' THEN t.balance_delta
                WHEN t.transaction_type = 'REFUND_REVERT' THEN t.balance_delta ELSE 0 END)
           <> CASE WHEN c.status IN ('REFUND_PENDING', 'REFUNDED') THEN -c.amount ELSE 0 END
    OR SUM(CASE WHEN t.transaction_type = 'REFUND' THEN 1 ELSE 0 END) <> c.refund_attempt
    OR SUM(CASE WHEN t.transaction_type = 'REFUND_REVERT' THEN 1 ELSE 0 END) > c.refund_attempt
    OR SUM(CASE WHEN t.transaction_type = 'REFUND' THEN 1 ELSE 0 END) <>
       SUM(CASE WHEN t.transaction_type = 'REFUND_REVERT' THEN 1 ELSE 0 END)
         + CASE WHEN c.status IN ('REFUND_PENDING', 'REFUNDED') THEN 1 ELSE 0 END
    OR SUM(CASE WHEN t.reserved_delta <> 0 OR t.credit_hold_id IS NOT NULL THEN 1 ELSE 0 END) > 0
    OR SUM(CASE WHEN (t.transaction_type = 'REFUND' AND t.balance_delta <> -c.amount)
                  OR (t.transaction_type = 'REFUND_REVERT' AND t.balance_delta <> c.amount)
                THEN 1 ELSE 0 END) > 0
    OR SUM(CASE WHEN t.transaction_type IN ('REFUND', 'REFUND_REVERT')
                  AND CAST(SUBSTRING_INDEX(t.operation_key, ':', -1) AS UNSIGNED) > c.refund_attempt
                THEN 1 ELSE 0 END) > 0
UNION
SELECT t.credit_transaction_id
FROM credit_transactions t
LEFT JOIN credit_charges c
       ON t.operation_key LIKE CONCAT('REFUND:', c.credit_charge_id, ':%')
       OR t.operation_key LIKE CONCAT('REFUND_REVERT:', c.credit_charge_id, ':%')
LEFT JOIN credit_wallets w ON w.credit_wallet_id = t.credit_wallet_id
WHERE t.transaction_type IN ('REFUND', 'REFUND_REVERT')
  AND (c.credit_charge_id IS NULL OR c.user_id <> w.user_id
       OR t.operation_key NOT REGEXP CONCAT('^', t.transaction_type, ':', c.credit_charge_id, ':[1-9][0-9]*$'));

-- name: INV-AU-19 REFUND_REVERT는 같은 충전·시도의 REFUND가 있어야 한다
SELECT v.credit_transaction_id
FROM credit_transactions v
LEFT JOIN credit_transactions r
       ON r.transaction_type = 'REFUND'
      AND r.operation_key = CONCAT('REFUND:',
          SUBSTRING_INDEX(SUBSTRING_INDEX(v.operation_key, ':', 2), ':', -1), ':',
          SUBSTRING_INDEX(v.operation_key, ':', -1))
WHERE v.transaction_type = 'REFUND_REVERT' AND r.credit_transaction_id IS NULL;

-- name: INV-AU-20 모의 출금과 WITHDRAW 내역은 금액·지갑 주인이 일치한다
SELECT w.credit_withdrawal_id
FROM credit_withdrawals w
LEFT JOIN credit_transactions t
       ON t.transaction_type = 'WITHDRAW'
      AND t.operation_key = CONCAT('WITHDRAW:', w.credit_withdrawal_id)
LEFT JOIN credit_wallets cw ON cw.credit_wallet_id = t.credit_wallet_id
GROUP BY w.credit_withdrawal_id, w.user_id, w.amount
HAVING COUNT(t.credit_transaction_id) <> 1
    OR MAX(t.balance_delta) <> -w.amount
    OR MAX(t.reserved_delta) <> 0
    OR MAX(t.credit_hold_id) IS NOT NULL
    OR MAX(cw.user_id) <> w.user_id
UNION
SELECT t.credit_transaction_id
FROM credit_transactions t
LEFT JOIN credit_withdrawals w
       ON t.operation_key = CONCAT('WITHDRAW:', w.credit_withdrawal_id)
LEFT JOIN credit_wallets cw ON cw.credit_wallet_id = t.credit_wallet_id
WHERE t.transaction_type = 'WITHDRAW'
  AND (w.credit_withdrawal_id IS NULL
       OR w.user_id <> cw.user_id
       OR t.balance_delta <> -w.amount
       OR t.reserved_delta <> 0
       OR t.credit_hold_id IS NOT NULL);

-- name: INV-AU-18 판매자 지급과 배포 후 SOLD 결과는 일치하고 SALE 내역은 유효한 결과에만 있다
SELECT r.auction_id
FROM auction_results r
JOIN auctions a ON a.auction_id = r.auction_id
LEFT JOIN auction_bids b ON b.auction_bid_id = r.winning_bid_id
LEFT JOIN credit_transactions t
       ON t.transaction_type = 'SALE' AND t.operation_key = CONCAT('SALE:', r.auction_id)
LEFT JOIN credit_wallets w ON w.credit_wallet_id = t.credit_wallet_id
WHERE r.seller_credited_amount IS NOT NULL
GROUP BY r.auction_id, r.result_type, r.seller_credited_amount, a.seller_user_id, b.bid_amount
HAVING r.result_type <> 'SOLD'
    OR COUNT(t.operation_key) <> 1
    OR MAX(t.balance_delta) <> r.seller_credited_amount
    OR MAX(t.reserved_delta) <> 0
    OR MAX(w.user_id) <> a.seller_user_id
    OR b.bid_amount IS NULL
    OR r.seller_credited_amount <> b.bid_amount
UNION
SELECT t.credit_transaction_id
FROM credit_transactions t
LEFT JOIN auction_results r
       ON r.auction_id = CAST(SUBSTRING(t.operation_key, 6) AS UNSIGNED)
LEFT JOIN auctions a ON a.auction_id = r.auction_id
LEFT JOIN credit_wallets w ON w.credit_wallet_id = t.credit_wallet_id
WHERE t.transaction_type = 'SALE'
  AND (r.auction_id IS NULL OR r.result_type <> 'SOLD' OR r.seller_credited_amount IS NULL
       OR w.user_id <> a.seller_user_id
       OR t.balance_delta <> r.seller_credited_amount OR t.reserved_delta <> 0);

-- name: INV-AU-21 탈퇴 회원 지갑에는 묶인 크레딧이 없고 FORFEIT은 유효한 단일 소멸 내역이다
SELECT w.credit_wallet_id
FROM credit_wallets w
JOIN users u ON u.id = w.user_id
WHERE u.status = 'WITHDRAWN' AND w.reserved_amount <> 0
UNION
SELECT t.credit_transaction_id
FROM credit_transactions t
JOIN credit_wallets w ON w.credit_wallet_id = t.credit_wallet_id
JOIN users u ON u.id = w.user_id
WHERE t.transaction_type = 'FORFEIT'
  AND (u.status <> 'WITHDRAWN' OR t.balance_delta >= 0 OR t.reserved_delta <> 0
       OR t.credit_hold_id IS NOT NULL OR t.operation_key <> CONCAT('FORFEIT:', w.credit_wallet_id))
UNION
SELECT w.credit_wallet_id
FROM credit_wallets w
JOIN credit_transactions t ON t.credit_wallet_id = w.credit_wallet_id AND t.transaction_type = 'FORFEIT'
GROUP BY w.credit_wallet_id
HAVING COUNT(*) > 1;
