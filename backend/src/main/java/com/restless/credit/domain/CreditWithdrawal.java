package com.restless.credit.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.Objects;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** 실제 송금 없이 지갑 크레딧을 차감한 모의 출금 요청. */
@Entity
@Table(name = "credit_withdrawals")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class CreditWithdrawal {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "credit_withdrawal_id")
    private Long id;

    private Long userId;
    private long amount;
    private String requestKey;

    @JdbcTypeCode(SqlTypes.TIMESTAMP_UTC)
    private Instant createdAt;

    public static CreditWithdrawal requested(Long userId, long amount, String requestKey, Instant createdAt) {
        CreditWithdrawal withdrawal = new CreditWithdrawal();
        withdrawal.userId = Objects.requireNonNull(userId);
        withdrawal.amount = amount;
        withdrawal.requestKey = Objects.requireNonNull(requestKey);
        withdrawal.createdAt = Objects.requireNonNull(createdAt);
        return withdrawal;
    }
}
