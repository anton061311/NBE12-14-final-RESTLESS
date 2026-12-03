package com.restless.payment;

import com.restless.payment.domain.*;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import java.time.Instant;
import static org.assertj.core.api.Assertions.*;

class PaymentOperationReviewTest {
    private static final Instant NOW = PaymentTest.NOW;

    @Test
    void processingBoundaryUsesApprovalStartDespitePolling() {
        Payment p = PaymentTest.at(PaymentStatus.PROCESSING);
        p.recordReconciliationCheck(NOW.plusSeconds(299));
        assertThat(p.registerOperationReview(NOW.plusSeconds(299))).isFalse();
        assertThat(p.registerOperationReview(NOW.plusSeconds(300))).isTrue();
        assertThat(p.registerOperationReview(NOW.plusSeconds(301))).isFalse();
        assertThat(p.getOperationReviewAt()).isEqualTo(NOW.plusSeconds(300));
        assertThat(p.getUpdatedAt()).isEqualTo(NOW.plusSeconds(299));
    }

    @Test
    void unknownBoundaryUsesFirstUnknownNotApprovalStart() {
        Payment p = PaymentTest.at(PaymentStatus.PROCESSING);
        p.markUnknown(NOW.plusSeconds(200));
        assertThat(p.registerOperationReview(NOW.plusSeconds(499))).isFalse();
        assertThat(p.registerOperationReview(NOW.plusSeconds(500))).isTrue();
    }

    @Test
    void legacyProcessingWithoutStartIsImmediatelyVisible() {
        Payment p = PaymentTest.at(PaymentStatus.PROCESSING);
        ReflectionTestUtils.setField(p, "approvalStartedAt", null);
        assertThat(p.registerOperationReview(NOW)).isTrue();
    }

    @Test
    void terminalTransitionsResolveOnceAndCannotReopenEvenThroughCompensation() {
        for (boolean approved : new boolean[]{true, false}) {
            Payment p = PaymentTest.at(PaymentStatus.UNKNOWN);
            p.registerOperationReview(NOW.plusSeconds(300));
            if (approved) {
                p.approve(NOW, NOW.plusSeconds(301));
                p.requestCancel(NOW.plusSeconds(302));
                p.revertCancel(NOW.plusSeconds(303));
            } else p.fail("DECLINED", "declined", NOW.plusSeconds(301));
            assertThat(p.getOperationReviewOpenAt()).isNull();
            assertThat(p.getOperationReviewResolvedAt()).isEqualTo(NOW.plusSeconds(301));
            assertThat(p.getOperationReviewAt()).isEqualTo(NOW.plusSeconds(300));
            assertThat(p.registerOperationReview(NOW.plusSeconds(1000))).isFalse();
        }
    }

    @Test
    void onlyApprovalPendingStatesAreEligible() {
        for (PaymentStatus status : PaymentStatus.values()) {
            if (status == PaymentStatus.PROCESSING || status == PaymentStatus.UNKNOWN) continue;
            assertThat(PaymentTest.at(status).registerOperationReview(NOW.plusSeconds(600)))
                    .as(status.name()).isFalse();
        }
    }
}
