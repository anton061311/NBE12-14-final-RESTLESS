package com.restless.drop.infrastructure;

import com.restless.drop.domain.DropAgentDelegation;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

public interface DropAgentDelegationRepository extends JpaRepository<DropAgentDelegation, Long> {

    Optional<DropAgentDelegation> findByIdAndUserId(Long id, Long userId);

    List<DropAgentDelegation> findTop50ByUserIdOrderByIdDesc(Long userId);

    /** 조건 확인과 횟수 차감을 한 문장으로 한다. 0이면 맡긴 범위를 벗어났거나 끝난 위임이다. */
    @Modifying
    @Query("update DropAgentDelegation d set d.usedHolds = d.usedHolds + 1"
            + " where d.id = :id and d.userId = :userId and d.dropId = :dropId and d.variantId = :variantId"
            + " and d.maxPriceAmount >= :priceAmount and d.usedHolds < d.maxHolds"
            + " and d.revokedAt is null and d.expiresAt > :now")
    int consumeHold(Long id, Long userId, Long dropId, Long variantId, long priceAmount, Instant now);

    @Modifying
    @Query("update DropAgentDelegation d set d.revokedAt = :now"
            + " where d.id = :id and d.userId = :userId and d.revokedAt is null")
    int revoke(Long id, Long userId, Instant now);

    /** 회원 행의 탈퇴 상태를 먼저 DB에 보낸 뒤 지운다. 회원, 위임 순서로 잠가야 점유와 교착되지 않는다. */
    @Modifying(flushAutomatically = true)
    @Query("delete from DropAgentDelegation d where d.userId = :userId")
    int deleteByMember(Long userId);
}
