package com.restless.credit.infrastructure;

import com.restless.credit.domain.CreditCharge;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import com.restless.credit.domain.CreditChargeStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface CreditChargeRepository extends JpaRepository<CreditCharge, Long> {
    Optional<CreditCharge> findByUserIdAndRequestKey(Long userId, String requestKey);

    Page<CreditCharge> findByUserIdAndStatusIn(Long userId, java.util.Collection<CreditChargeStatus> statuses,
                                               Pageable pageable);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select c from CreditCharge c where c.id = :id")
    Optional<CreditCharge> findByIdForUpdate(@Param("id") Long id);
}
