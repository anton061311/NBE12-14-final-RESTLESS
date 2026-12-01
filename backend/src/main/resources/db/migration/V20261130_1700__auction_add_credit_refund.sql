-- 충전 환불 상태와 원장 유형을 추가한다. DEFAULT 0으로 이전 버전 서버의 충전 INSERT도 유효하게 유지한다.
ALTER TABLE credit_transactions
    DROP CHECK ck_credit_transactions_type,
    ADD CONSTRAINT ck_credit_transactions_type CHECK
        (transaction_type IN ('GRANT', 'HOLD', 'RELEASE', 'CAPTURE', 'CHARGE', 'SALE', 'REFUND', 'REFUND_REVERT'));

ALTER TABLE credit_charges
    ADD COLUMN refund_attempt INT NOT NULL DEFAULT 0,
    DROP CHECK ck_credit_charges_status,
    ADD CONSTRAINT ck_credit_charges_status CHECK
        ((status = 'READY' AND paid_payment_id IS NULL AND paid_at IS NULL AND refund_attempt = 0)
            OR (status = 'PAID' AND paid_payment_id IS NOT NULL AND paid_at IS NOT NULL AND refund_attempt >= 0)
            OR (status IN ('REFUND_PENDING', 'REFUNDED') AND paid_payment_id IS NOT NULL
                AND paid_at IS NOT NULL AND refund_attempt >= 1));
