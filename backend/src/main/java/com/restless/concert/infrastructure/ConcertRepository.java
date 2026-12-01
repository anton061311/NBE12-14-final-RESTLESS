package com.restless.concert.infrastructure;

import com.restless.concert.domain.Concert;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Lock;
import jakarta.persistence.LockModeType;
import java.util.Optional;

public interface ConcertRepository extends JpaRepository<Concert, Long> {
    Page<Concert> findAllByPublishedTrueAndDeletedAtIsNull(Pageable pageable);

    java.util.Optional<Concert> findByIdAndPublishedTrueAndDeletedAtIsNull(Long id);

    @org.springframework.data.jpa.repository.Query("select c.published from Concert c join Performance p on p.concertId = c.id where p.id = :performanceId and p.deletedAt is null and c.deletedAt is null")
    Optional<Boolean> isPerformancePublished(@org.springframework.data.repository.query.Param("performanceId") Long performanceId);

    Page<Concert> findAllBySellerIdAndDeletedAtIsNull(Long sellerId, Pageable pageable);

    Page<Concert> findAllByDeletedAtIsNull(Pageable pageable);
    Optional<Concert> findByIdAndDeletedAtIsNull(Long id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @org.springframework.data.jpa.repository.Query("select c from Concert c where c.id = :id and c.deletedAt is null")
    Optional<Concert> findLockedById(@org.springframework.data.repository.query.Param("id") Long id);
}
