package com.restless.drop.domain;

import com.restless.common.error.ErrorCode;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.Optional;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** 회원이 에이전트에게 맡긴 구매 한 건. 옵션 하나, 최고 가격, 점유 횟수, 배송지를 회원이 정해 둔다. */
@Entity
@Table(name = "drop_agent_delegations")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class DropAgentDelegation {

    /** 결제를 한두 번 놓쳐도 다시 잡을 수 있고, 재고가 묶이는 시간은 점유 기한의 세 배로 끝난다. */
    public static final int MAX_HOLDS = 3;

    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Column(name = "user_id", nullable = false)
    private Long userId;
    @Column(name = "drop_id", nullable = false)
    private Long dropId;
    @Column(name = "variant_id", nullable = false)
    private Long variantId;
    @Column(name = "agent_name", nullable = false, length = 50)
    private String agentName;
    @Column(name = "max_price_amount", nullable = false)
    private long maxPriceAmount;
    @Column(name = "max_holds", nullable = false)
    private int maxHolds;
    /** 조건부 UPDATE로만 올린다 (DropAgentDelegationRepository.consumeHold). */
    @Column(name = "used_holds", nullable = false, updatable = false)
    private int usedHolds;
    @Column(nullable = false, length = 50)
    private String recipient;
    @Column(nullable = false, length = 20)
    private String phone;
    @Column(nullable = false)
    private String address;
    @JdbcTypeCode(SqlTypes.TIMESTAMP_UTC)
    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;
    @JdbcTypeCode(SqlTypes.TIMESTAMP_UTC)
    @Column(name = "revoked_at")
    private Instant revokedAt;
    @JdbcTypeCode(SqlTypes.TIMESTAMP_UTC)
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    public static DropAgentDelegation grant(Long userId, Long dropId, Long variantId, String agentName,
            long maxPriceAmount, String recipient, String phone, String address, Instant expiresAt, Instant now) {
        var delegation = new DropAgentDelegation();
        delegation.userId = userId;
        delegation.dropId = dropId;
        delegation.variantId = variantId;
        delegation.agentName = agentName;
        delegation.maxPriceAmount = maxPriceAmount;
        delegation.maxHolds = MAX_HOLDS;
        delegation.recipient = recipient;
        delegation.phone = phone;
        delegation.address = address;
        delegation.expiresAt = expiresAt;
        delegation.createdAt = now;
        return delegation;
    }

    public boolean isActive(Instant now) {
        return revokedAt == null && now.isBefore(expiresAt);
    }

    /** 지금 이 옵션을 이 가격에 점유할 수 없는 이유. 없으면 빈 값. */
    public Optional<ErrorCode> holdRejection(Long dropId, Long variantId, long priceAmount, Instant now) {
        if (!isActive(now)) return Optional.of(ErrorCode.AGENT_DELEGATION_INACTIVE);
        if (!this.dropId.equals(dropId) || !this.variantId.equals(variantId) || priceAmount > maxPriceAmount) {
            return Optional.of(ErrorCode.AGENT_DELEGATION_OUT_OF_SCOPE);
        }
        return usedHolds < maxHolds ? Optional.empty() : Optional.of(ErrorCode.AGENT_DELEGATION_LIMIT_REACHED);
    }
}
