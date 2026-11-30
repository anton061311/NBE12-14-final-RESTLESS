-- 낙찰 대금을 판매자 크레딧 지갑에 지급한다. 배포 전 경매는 소급 지급하지 않는다.

ALTER TABLE credit_transactions
    DROP CHECK ck_credit_transactions_type,
    ADD CONSTRAINT ck_credit_transactions_type CHECK
        (transaction_type IN ('GRANT', 'HOLD', 'RELEASE', 'CAPTURE', 'CHARGE', 'SALE'));

ALTER TABLE auction_results
    ADD COLUMN seller_credited_amount BIGINT NULL,
    ADD CONSTRAINT ck_auction_results_seller_credited_amount CHECK (
        (seller_credited_amount IS NULL)
        OR (result_type = 'SOLD' AND seller_credited_amount > 0)
    );
