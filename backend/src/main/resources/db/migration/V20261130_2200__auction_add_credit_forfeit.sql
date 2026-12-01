-- 탈퇴 회원의 남은 크레딧 소멸 내역을 원장 종류로 허용한다.
ALTER TABLE credit_transactions
    DROP CHECK ck_credit_transactions_type,
    ADD CONSTRAINT ck_credit_transactions_type CHECK
        (transaction_type IN ('GRANT', 'HOLD', 'RELEASE', 'CAPTURE', 'CHARGE', 'SALE', 'REFUND', 'REFUND_REVERT', 'WITHDRAW', 'FORFEIT'));
