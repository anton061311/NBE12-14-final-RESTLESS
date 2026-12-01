package com.restless.credit.application;

import com.restless.member.application.MemberWithdrawnEvent;
import java.time.Clock;
import lombok.RequiredArgsConstructor;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 탈퇴하면 남은 크레딧을 소멸한다 (TX-AU-9). */
@Component
@RequiredArgsConstructor
public class CreditMemberWithdrawnListener {
    private final CreditWalletService wallets;
    private final Clock clock;

    /**
     * 핵심 상태를 리스너에 두지 않는 규칙의 예외다. 탈퇴 트랜잭션 안에서 동기로 돌아 실패하면 탈퇴와 토큰 폐기도 롤백된다.
     * AFTER_COMMIT이나 비동기로 바꾸지 않는다.
     */
    @EventListener
    @Transactional(propagation = Propagation.MANDATORY)
    public void onMemberWithdrawn(MemberWithdrawnEvent event) {
        wallets.forfeitOnWithdrawal(event.userId(), clock.instant());
    }
}
