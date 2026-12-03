package com.restless.payment.api;

import com.restless.common.error.BusinessException;
import com.restless.common.error.ErrorCode;
import com.restless.payment.application.PaymentOperationReviewQuery;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/admin/payments/operation-reviews")
@RequiredArgsConstructor
public class PaymentOperationReviewController {
    private final PaymentOperationReviewQuery query;

    @GetMapping
    public PaymentOperationReviewQuery.Reviews list(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        if (page < 0 || size < 1 || size > 100) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST,
                    "page는 0 이상, size는 1에서 100 사이여야 합니다.");
        }
        return query.list(page, size);
    }
}
