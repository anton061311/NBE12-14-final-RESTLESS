package com.restless.credit.application;

import com.restless.common.error.BusinessException;
import com.restless.common.error.ErrorCode;
import com.restless.credit.domain.CreditWithdrawal;
import com.restless.credit.infrastructure.CreditWithdrawalRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 주최자 크레딧 모의 출금 (#624). 실제 송금이나 PG 호출은 하지 않는다. */
@Service
public class CreditWithdrawalService {
    private static final String REQUEST_KEY_UNIQUE = "uk_credit_withdrawals_user_request_key";

    private final CreditWithdrawalRepository withdrawals;
    private final CreditWalletService wallets;
    private final Clock clock;
    private final TransactionTemplate transaction;

    public CreditWithdrawalService(CreditWithdrawalRepository withdrawals, CreditWalletService wallets,
            Clock clock, PlatformTransactionManager transactionManager) {
        this.withdrawals = withdrawals;
        this.wallets = wallets;
        this.clock = clock;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    /** 같은 요청 키는 기존 출금으로 재생하고, 신규 출금은 지갑·출금·원장을 한 트랜잭션에 기록한다. */
    public WithdrawalResult create(Long userId, long amount, String requestKey) {
        if (amount < 1_000) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, Map.of("field", "amount"));
        }

        Optional<CreditWithdrawal> previous = withdrawals.findByUserIdAndRequestKey(userId, requestKey);
        if (previous.isPresent()) {
            return replay(previous.get(), amount, wallets.availableAmount(userId));
        }

        try {
            return transaction.execute(status -> withdraw(userId, amount, requestKey));
        } catch (DataIntegrityViolationException e) {
            if (!String.valueOf(e.getMostSpecificCause().getMessage()).contains(REQUEST_KEY_UNIQUE)) throw e;
            CreditWithdrawal withdrawal = withdrawals.findByUserIdAndRequestKey(userId, requestKey)
                    .orElseThrow(() -> e);
            return replay(withdrawal, amount, wallets.availableAmount(userId));
        }
    }

    /**
     * 출금 행을 먼저 저장해 같은 키를 UNIQUE로 줄 세운 뒤 지갑을 잠근다. 잔액이 부족하면 출금 행까지 롤백된다.
     * 없는 키를 FOR UPDATE로 찾으면 빈 구간이 잠겨 다른 회원의 출금과 교착되므로 쓰지 않는다.
     */
    private WithdrawalResult withdraw(Long userId, long amount, String requestKey) {
        Instant now = clock.instant();
        CreditWithdrawal withdrawal = withdrawals.saveAndFlush(
                CreditWithdrawal.requested(userId, amount, requestKey, now));
        long available = wallets.withdraw(userId, withdrawal.getId(), amount, now);
        return new WithdrawalResult(withdrawal, available, false);
    }

    private static WithdrawalResult replay(CreditWithdrawal withdrawal, long amount, long availableAmount) {
        if (withdrawal.getAmount() != amount) {
            throw new BusinessException(ErrorCode.IDEMPOTENCY_KEY_CONFLICT,
                    Map.of("header", "Idempotency-Key"));
        }
        return new WithdrawalResult(withdrawal, availableAmount, true);
    }

    public record WithdrawalResult(CreditWithdrawal withdrawal, long availableAmount, boolean replay) {}
}
