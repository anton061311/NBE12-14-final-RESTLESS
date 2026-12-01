package com.restless.ticketing.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** 좌석별 발급 티켓. 내부 PK와 사용자에게 제공하는 UUID 티켓번호를 구분한다. */
@Entity
@Table(name = "tickets")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Ticket {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "reservation_id", nullable = false)
    private Long reservationId;

    @Column(name = "performance_id", nullable = false)
    private Long performanceId;

    @Column(name = "performance_seat_id", nullable = false)
    private Long performanceSeatId;

    @Column(name = "ticket_no", nullable = false, length = 50, updatable = false)
    private String ticketNo;

    @Column(name = "price_amount", nullable = false)
    private long priceAmount;

    @Column(nullable = false, length = 20)
    private String status;

    @JdbcTypeCode(SqlTypes.TIMESTAMP_UTC)
    @Column(name = "issued_at", nullable = false, updatable = false)
    private Instant issuedAt;

    @JdbcTypeCode(SqlTypes.TIMESTAMP_UTC)
    @Column(name = "used_at")
    private Instant usedAt;

    @JdbcTypeCode(SqlTypes.TIMESTAMP_UTC)
    @Column(name = "cancelled_at")
    private Instant cancelledAt;

    private Ticket(Long reservationId, Long performanceId, Long performanceSeatId,
                   long priceAmount, String status, Instant now) {
        this.reservationId = Objects.requireNonNull(reservationId);
        this.performanceId = Objects.requireNonNull(performanceId);
        this.performanceSeatId = Objects.requireNonNull(performanceSeatId);
        this.priceAmount = priceAmount;
        this.status = Objects.requireNonNull(status);
        this.issuedAt = Objects.requireNonNull(now);
        this.ticketNo = UUID.randomUUID().toString();
    }

    /** 실제 예매 확정의 최초 발급 상태는 ISSUED다. */
    public static Ticket issue(Long reservationId, Long performanceId, Long performanceSeatId,
                               long priceAmount, Instant now) {
        return new Ticket(reservationId, performanceId, performanceSeatId, priceAmount, "ISSUED", now);
    }

    public static Ticket issue(Long reservationId, Long performanceId, Long performanceSeatId,
                               long priceAmount, String status, Instant now) {
        return new Ticket(reservationId, performanceId, performanceSeatId, priceAmount, status, now);
    }

    /** 주최 측 취소는 환불 결과와 별개로 티켓을 먼저 취소 표시한다. */
    public void cancelForOrganizer(Instant now) {
        cancelForRefund(now);
    }

    public void cancelForRefund(Instant now) {
        if (!"ISSUED".equals(status) || usedAt != null || cancelledAt != null) {
            throw new IllegalStateException("사용하지 않은 발급 티켓만 환불 취소할 수 있습니다.");
        }
        status = "CANCELLED";
        cancelledAt = Objects.requireNonNull(now);
    }
}
