package com.restless.credit.api;

import com.restless.auth.LoginMember;
import com.restless.common.error.BusinessException;
import com.restless.common.error.ErrorCode;
import com.restless.credit.application.CreditWithdrawalService;
import com.restless.credit.application.CreditWithdrawalService.WithdrawalResult;
import com.restless.credit.domain.CreditWithdrawal;
import java.math.BigDecimal;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/me/credit-withdrawals")
@RequiredArgsConstructor
public class CreditWithdrawalController {
    private final CreditWithdrawalService service;

    @PostMapping
    public ResponseEntity<WithdrawalResponse> create(@LoginMember Long userId,
            @RequestHeader("Idempotency-Key") String requestKey, @RequestBody WithdrawalRequest body) {
        if (requestKey.isBlank() || requestKey.length() > 64) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "Idempotency-Key 형식이 올바르지 않습니다.",
                    Map.of("header", "Idempotency-Key"));
        }
        long amount = amount(body);
        WithdrawalResult result = service.create(userId, amount, requestKey);
        return ResponseEntity.status(result.replay() ? HttpStatus.OK : HttpStatus.CREATED)
                .body(WithdrawalResponse.of(result.withdrawal(), result.availableAmount()));
    }

    private static long amount(WithdrawalRequest body) {
        BigDecimal value = body == null ? null : body.amount();
        if (value == null) invalidAmount();
        long amount;
        try {
            amount = value.longValueExact();
        } catch (ArithmeticException e) {
            invalidAmount();
            return 0;
        }
        if (amount < 1_000) invalidAmount();
        return amount;
    }

    private static void invalidAmount() {
        throw new BusinessException(ErrorCode.INVALID_REQUEST, "amount는 1,000 이상의 정수여야 합니다.",
                Map.of("field", "amount"));
    }

    public record WithdrawalRequest(BigDecimal amount) {}

    public record WithdrawalResponse(Long withdrawalId, long amount, java.time.Instant createdAt,
                                     long availableAmount) {
        static WithdrawalResponse of(CreditWithdrawal withdrawal, long availableAmount) {
            return new WithdrawalResponse(withdrawal.getId(), withdrawal.getAmount(), withdrawal.getCreatedAt(),
                    availableAmount);
        }
    }
}
