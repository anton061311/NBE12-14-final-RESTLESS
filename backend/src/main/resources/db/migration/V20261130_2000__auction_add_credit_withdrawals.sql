-- 실제 송금 없이 크레딧 출금을 기록하고, 출금 내역 종류를 원장 CHECK에 허용한다.
CREATE TABLE credit_withdrawals
(
    credit_withdrawal_id BIGINT      NOT NULL AUTO_INCREMENT,
    user_id              BIGINT      NOT NULL,
    amount               BIGINT      NOT NULL,
    request_key          VARCHAR(64) NOT NULL,
    created_at           DATETIME(6) NOT NULL,
    CONSTRAINT pk_credit_withdrawals PRIMARY KEY (credit_withdrawal_id),
    CONSTRAINT uk_credit_withdrawals_user_request_key UNIQUE (user_id, request_key),
    CONSTRAINT fk_credit_withdrawals_user FOREIGN KEY (user_id) REFERENCES users (id),
    CONSTRAINT ck_credit_withdrawals_amount CHECK (amount >= 1000)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci;

ALTER TABLE credit_transactions
    DROP CHECK ck_credit_transactions_type,
    ADD CONSTRAINT ck_credit_transactions_type CHECK
        (transaction_type IN ('GRANT', 'HOLD', 'RELEASE', 'CAPTURE', 'CHARGE', 'SALE', 'REFUND', 'REFUND_REVERT', 'WITHDRAW'));
