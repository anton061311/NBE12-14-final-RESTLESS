package com.restless.member.infrastructure;

import com.restless.member.domain.Member;
import com.restless.member.domain.MemberStatus;
import java.util.Optional;
import java.util.List;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.data.jpa.repository.JpaRepository;

public interface MemberRepository extends JpaRepository<Member, Long> {

    @Query("select m.id from Member m where m.role = com.restless.member.domain.MemberRole.ADMIN"
            + " and m.status = com.restless.member.domain.MemberStatus.ACTIVE and m.id > :afterId order by m.id")
    List<Long> findActiveAdminIdsAfter(@Param("afterId") Long afterId, Pageable page);

    Optional<Member> findByEmail(String email);

    boolean existsByEmail(String email);

    boolean existsByIdAndStatus(Long id, MemberStatus status);
}
