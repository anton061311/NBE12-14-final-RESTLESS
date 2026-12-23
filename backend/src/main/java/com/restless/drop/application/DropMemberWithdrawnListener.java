package com.restless.drop.application;

import com.restless.drop.infrastructure.DropAgentDelegationRepository;
import com.restless.member.application.MemberWithdrawnEvent;
import lombok.RequiredArgsConstructor;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 탈퇴하면 그 회원이 에이전트에게 맡긴 위임을 배송지와 함께 지운다.
 * 탈퇴와 같은 트랜잭션에서 동기로 돈다. 지우지 못하면 탈퇴도 롤백된다. AFTER_COMMIT이나 비동기로 바꾸지 않는다.
 */
@Component
@RequiredArgsConstructor
class DropMemberWithdrawnListener {

    private final DropAgentDelegationRepository delegations;

    @EventListener
    @Transactional(propagation = Propagation.MANDATORY)
    public void onMemberWithdrawn(MemberWithdrawnEvent event) {
        delegations.deleteByMember(event.userId());
    }
}
