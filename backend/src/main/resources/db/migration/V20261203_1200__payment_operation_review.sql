-- Approval-result delay monitoring; does not change payment or resource states.
ALTER TABLE payments
    ADD COLUMN operation_review_at DATETIME(6) NULL,
    ADD COLUMN operation_review_open_at DATETIME(6) NULL,
    ADD COLUMN operation_review_resolved_at DATETIME(6) NULL,
    ADD INDEX idx_payments_operation_review_open (operation_review_open_at, id);
