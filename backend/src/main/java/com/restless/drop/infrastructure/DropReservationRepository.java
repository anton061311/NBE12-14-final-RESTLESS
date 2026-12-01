package com.restless.drop.infrastructure;

import com.restless.drop.domain.DropReservation;
import com.restless.drop.domain.DropReservationStatus;
import java.util.Collection;
import java.util.Optional;
import java.time.Instant;
import java.util.List;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.repository.query.Param;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.JpaRepository;

public interface DropReservationRepository extends JpaRepository<DropReservation, Long> {
    Optional<DropReservation> findByOrderId(Long orderId);

    boolean existsByUserIdAndStatusIn(Long userId, Collection<DropReservationStatus> statuses);

    Optional<DropReservation> findByDropIdAndUserIdAndRequestKey(Long dropId, Long userId, String requestKey);
    Optional<DropReservation> findByIdAndDropIdAndUserId(Long id, Long dropId, Long userId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from DropReservation r where r.id = :id")
    Optional<DropReservation> findByIdForUpdate(Long id);

    /**
     * 삭제된 드롭의 결제 완료 점유. 환불이 끝나면 RESTORED가 되어 빠진다 (#430).
     * {@code cutoff} 이후에 삭제된 드롭은 다음 실행으로 넘긴다 (#435).
     */
    @Query("select r.id from DropReservation r, Drop d where d.id = r.dropId"
            + " and d.status = com.restless.drop.domain.DropStatus.CANCELLED"
            + " and (d.cancelledAt is null or d.cancelledAt < :cutoff)"
            + " and r.status = com.restless.drop.domain.DropReservationStatus.CONFIRMED"
            + " and r.id > :after order by r.id")
    List<Long> findCancelRefundCandidates(Instant cutoff, Long after, Pageable page);

    @Query("select r.id from DropReservation r where r.status = com.restless.drop.domain.DropReservationStatus.RESERVED "
            + "and r.expiresAt <= :now order by r.expiresAt, r.id")
    List<Long> findExpiryCandidates(Instant now, Pageable page);

    /** 취소 알림 수신자를 점유 기본 키 순으로 잠금 없이 페이지 조회한다. */
    @Query("select new com.restless.drop.infrastructure.DropNotificationRecipient(r.id, r.userId, r.orderId) "
            + "from DropReservation r where r.dropId = :dropId "
            + "and r.status = com.restless.drop.domain.DropReservationStatus.CONFIRMED "
            + "and r.id > :afterId order by r.id")
    List<DropNotificationRecipient> findNotificationRecipients(@Param("dropId") Long dropId,
                                                                @Param("afterId") Long afterId, Pageable page);
}
