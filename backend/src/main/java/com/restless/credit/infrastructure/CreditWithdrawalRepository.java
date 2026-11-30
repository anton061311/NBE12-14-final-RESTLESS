package com.restless.credit.infrastructure;

import com.restless.credit.domain.CreditWithdrawal;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface CreditWithdrawalRepository extends JpaRepository<CreditWithdrawal, Long> {
    Optional<CreditWithdrawal> findByUserIdAndRequestKey(Long userId, String requestKey);
}
