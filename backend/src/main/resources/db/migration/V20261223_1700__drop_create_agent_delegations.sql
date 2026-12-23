-- 회원이 에이전트에게 맡긴 드롭 구매. 에이전트는 이 행에 적힌 옵션, 가격, 횟수 안에서만 재고를 점유한다.
CREATE TABLE drop_agent_delegations
(
    id               BIGINT       NOT NULL AUTO_INCREMENT,
    user_id          BIGINT       NOT NULL,
    drop_id          BIGINT       NOT NULL,
    variant_id       BIGINT       NOT NULL,
    agent_name       VARCHAR(50)  NOT NULL,
    max_price_amount BIGINT       NOT NULL,
    max_holds        INT          NOT NULL,
    used_holds       INT          NOT NULL DEFAULT 0,
    recipient        VARCHAR(50)  NOT NULL,
    phone            VARCHAR(20)  NOT NULL,
    address          VARCHAR(255) NOT NULL,
    expires_at       DATETIME(6)  NOT NULL,
    revoked_at       DATETIME(6)  NULL,
    created_at       DATETIME(6)  NOT NULL,
    CONSTRAINT pk_drop_agent_delegations PRIMARY KEY (id),
    CONSTRAINT fk_drop_agent_delegations_user FOREIGN KEY (user_id) REFERENCES users (id),
    CONSTRAINT fk_drop_agent_delegations_drop FOREIGN KEY (drop_id) REFERENCES drops (id),
    CONSTRAINT fk_drop_agent_delegations_variant FOREIGN KEY (variant_id) REFERENCES drop_variants (id),
    CONSTRAINT ck_drop_agent_delegations_price CHECK (max_price_amount >= 0),
    CONSTRAINT ck_drop_agent_delegations_holds CHECK (used_holds >= 0 AND used_holds <= max_holds)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci;
